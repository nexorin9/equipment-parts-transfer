package io.hospital.eqparts;

import io.hospital.eqparts.binding.BindingEngine;
import io.hospital.eqparts.binding.TransitDecider;
import io.hospital.eqparts.domain.Conclusion;
import io.hospital.eqparts.domain.DemandRequest;
import io.hospital.eqparts.domain.PartsSnapshot;
import io.hospital.eqparts.domain.ReasonCode;
import io.hospital.eqparts.domain.SourceRef;
import io.hospital.eqparts.domain.Verdict;
import io.hospital.eqparts.gold.DecisionReport;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 在途 ETA 决策验收（Task 20，binding v6）：TAKE_NOW / WAIT_IN_TRANSIT /
 * NEED_SUBSTITUTE / ETA_INVALID 四类决策 + 可等天数边界 + 多条在途取最早与冲突并列 +
 * 决策与草稿条目一一对应 + reports/decisions.json 落盘。
 */
class TransitDeciderTest {

    private static final LocalDate FAULT = LocalDate.of(2026, 11, 1);

    private static PartsSnapshot row(int onHand, int reserved, String eta) {
        return new PartsSnapshot("WO-1", "EQ-1", "BS-200", "A", "SN-1", "0088005",
                onHand, reserved, eta, "城东库", "2026-01-01", "2026-12-31", "示例医疗", "HT-1",
                SourceRef.fileCell("transit-test", "备件库存", 3, "备件料号", "0088005"));
    }

    @Test
    @DisplayName("够用 → TAKE_NOW，带可用量与库位依据")
    void takeNowWhenSufficient() {
        TransitDecider.Result r = TransitDecider.computeStockDecision(row(2, 1, ""), 1, FAULT);
        assertAll(
                () -> assertEquals(TransitDecider.Decision.TAKE_NOW, r.decision()),
                () -> assertTrue(r.basis().stream().anyMatch(b -> b.contains("可用量 1 ≥ 需求 1")),
                        r.basis().toString()),
                () -> assertFalse(r.refs().isEmpty(), "决策带出处"));
    }

    @Test
    @DisplayName("不够但在途可等（≤14 天）→ WAIT_IN_TRANSIT")
    void waitInTransitWithinWindow() {
        TransitDecider.Result r = TransitDecider.computeStockDecision(row(1, 0, "2026-11-06"), 2, FAULT);
        assertAll(
                () -> assertEquals(TransitDecider.Decision.WAIT_IN_TRANSIT, r.decision()),
                () -> assertTrue(r.detail().contains("5 天"), r.detail()),
                () -> assertTrue(r.basis().stream().anyMatch(b -> b.contains("2026-11-06"))));
    }

    @Test
    @DisplayName("可等天数边界精确：14 天等、15 天转替代件")
    void waitableBoundary() {
        TransitDecider.Result edge14 = TransitDecider.computeStockDecision(row(1, 0, "2026-11-15"), 2, FAULT);
        TransitDecider.Result edge15 = TransitDecider.computeStockDecision(row(1, 0, "2026-11-16"), 2, FAULT);
        assertAll(
                () -> assertEquals(TransitDecider.Decision.WAIT_IN_TRANSIT, edge14.decision()),
                () -> assertEquals(TransitDecider.Decision.NEED_SUBSTITUTE, edge15.decision()),
                () -> assertTrue(edge15.detail().contains("等不起"), edge15.detail()));
    }

    @Test
    @DisplayName("无货无在途（在库 0）→ NEED_SUBSTITUTE 转兼容判定")
    void needSubstituteWhenZeroStock() {
        TransitDecider.Result r = TransitDecider.computeStockDecision(row(0, 0, ""), 1, FAULT);
        assertAll(
                () -> assertEquals(TransitDecider.Decision.NEED_SUBSTITUTE, r.decision()),
                () -> assertTrue(r.detail().contains("替代件"), r.detail()));
    }

    @Test
    @DisplayName("有库存但被占满且无在途 → STOCK_REJECT（firm 拒判，与金标准 N11 口径一致）")
    void stockRejectWhenOccupied() {
        TransitDecider.Result r = TransitDecider.computeStockDecision(row(2, 2, ""), 1, FAULT);
        assertEquals(TransitDecider.Decision.STOCK_REJECT, r.decision());
    }

    @Test
    @DisplayName("ETA 非法 → ETA_INVALID 并点名「在途单缺到货日期」")
    void invalidEta() {
        TransitDecider.Result r = TransitDecider.computeStockDecision(row(0, 0, "预计下周"), 1, FAULT);
        assertAll(
                () -> assertEquals(TransitDecider.Decision.ETA_INVALID, r.decision()),
                () -> assertTrue(r.detail().contains("在途单缺到货日期"), r.detail()));
    }

    @Test
    @DisplayName("多条在途记录：取最早 ETA；冲突 ETA 并列展示不擅自取一")
    void multipleEtasEarliestAndConflictListed() {
        // 分号分隔多条：取最早 2026-11-05。
        TransitDecider.Result multi = TransitDecider.computeStockDecision(
                row(1, 0, "2026-11-10;2026-11-05"), 2, FAULT);
        assertAll(
                () -> assertEquals(TransitDecider.Decision.WAIT_IN_TRANSIT, multi.decision()),
                () -> assertTrue(multi.basis().stream().anyMatch(b -> b.contains("2026-11-05")),
                        "依据要点名最早 ETA：" + multi.basis()),
                () -> assertEquals(2, multi.etas().size(), "冲突 ETA 并列展示"));

        // 一条合法一条非法：合法的照用，非法的在依据里点名。
        TransitDecider.Result mixed = TransitDecider.computeStockDecision(
                row(1, 0, "2026-11-06;尽快"), 2, FAULT);
        assertAll(
                () -> assertEquals(TransitDecider.Decision.WAIT_IN_TRANSIT, mixed.decision()),
                () -> assertTrue(mixed.basis().stream().anyMatch(b -> b.contains("尽快")),
                        "非法 ETA 要点名不采信：" + mixed.basis()));
    }

    @Test
    @DisplayName("数量字段缺失 / 脏在库 → 决策不适用（拒判路径优先）")
    void notApplicableForMissingOrDirty() {
        assertAll(
                () -> assertEquals(TransitDecider.Decision.NOT_APPLICABLE,
                        TransitDecider.computeStockDecision(row2(null, 1), 1, FAULT).decision()),
                () -> assertEquals(TransitDecider.Decision.NOT_APPLICABLE,
                        TransitDecider.computeStockDecision(row2(2, null), 1, FAULT).decision()),
                () -> assertEquals(TransitDecider.Decision.NOT_APPLICABLE,
                        TransitDecider.computeStockDecision(row2(-1, 0), 1, FAULT).decision()));
    }

    private static PartsSnapshot row2(Integer onHand, Integer reserved) {
        return new PartsSnapshot("WO-1", "EQ-1", "BS-200", "A", "SN-1", "0088005",
                onHand, reserved, "", "城东库", "2026-01-01", "2026-12-31", "示例医疗", "HT-1",
                SourceRef.fileCell("transit-test", null, 0, "备件料号", "0088005"));
    }

    @Test
    @DisplayName("引擎集成：三件需求 → 三份决策一一对应；金标准口径的判定码")
    void engineDecisionsMatchItems() {
        DemandRequest request = new DemandRequest("WO-1", "EQ-1", "SN-1", "BS-200", "A",
                FAULT.toString(),
                List.of(new DemandRequest.DemandItem("0088005", 1),
                        new DemandRequest.DemandItem("0088006", 2),
                        new DemandRequest.DemandItem("0088007", 1)));
        List<PartsSnapshot> rows = List.of(
                withSku("0088005", 2, 1, ""),
                withSku("0088006", 1, 0, "2026-11-06"),
                withSku("0088007", 0, 0, ""));
        BindingEngine.EvaluationResult result =
                new BindingEngine("engine-test").evaluateWithDecisions(request, rows);

        assertAll(
                () -> assertEquals(3, result.conclusions().size()),
                () -> assertEquals(3, result.decisions().size(), "决策条数与草稿条目数一致"),
                () -> assertEquals(TransitDecider.Decision.TAKE_NOW,
                        result.decisions().get("0088005").decision()),
                () -> assertEquals(TransitDecider.Decision.WAIT_IN_TRANSIT,
                        result.decisions().get("0088006").decision()),
                () -> assertEquals(TransitDecider.Decision.NEED_SUBSTITUTE,
                        result.decisions().get("0088007").decision()),
                () -> assertEquals(Verdict.ACCEPT, conclusionOf(result, "0088005").verdict()),
                () -> assertEquals(Verdict.UNRESOLVED, conclusionOf(result, "0088006").verdict()),
                () -> assertEquals(ReasonCode.WAIT_IN_TRANSIT, conclusionOf(result, "0088006").reason()),
                () -> assertEquals(Verdict.UNRESOLVED, conclusionOf(result, "0088007").verdict()),
                () -> assertEquals(ReasonCode.NEED_SUBSTITUTE, conclusionOf(result, "0088007").reason()));
    }

    private static Conclusion conclusionOf(BindingEngine.EvaluationResult r, String sku) {
        return r.conclusions().stream().filter(c -> c.sku().equals(sku)).findFirst().orElseThrow();
    }

    private static PartsSnapshot withSku(String sku, int onHand, int reserved, String eta) {
        return new PartsSnapshot("WO-1", "EQ-1", "BS-200", "A", "SN-1", sku,
                onHand, reserved, eta, "城东库", "2026-01-01", "2026-12-31", "示例医疗", "HT-1",
                SourceRef.fileCell("engine-test", "备件库存", 3, "备件料号", sku));
    }

    @Test
    @DisplayName("reports/decisions.json：三类决策各一例 + 重跑一致 + 一一对应")
    void decisionsReportIsWritten() throws Exception {
        Map<String, Object> first = DecisionReport.build();
        Map<String, Object> second = DecisionReport.build();
        ObjectMapper mapper = new ObjectMapper();
        assertEquals(mapper.writeValueAsString(first), mapper.writeValueAsString(second),
                "重跑必须一致（无时间戳）");

        Path out = Path.of("reports/decisions.json");
        Files.createDirectories(out.getParent());
        Files.writeString(out, mapper.writerWithDefaultPrettyPrinter().writeValueAsString(first),
                StandardCharsets.UTF_8);
        assertTrue(Files.exists(out));

        @SuppressWarnings("unchecked")
        Map<String, Object> summary = (Map<String, Object>) first.get("summary");
        @SuppressWarnings("unchecked")
        Map<String, Integer> counts = (Map<String, Integer>) summary.get("decisionCounts");
        assertAll(
                () -> assertTrue(summary.get("decisionMatchesItemCount") instanceof Boolean
                        && (Boolean) summary.get("decisionMatchesItemCount")),
                () -> assertTrue(counts.getOrDefault("TAKE_NOW", 0) >= 1, "TAKE_NOW 一例"),
                () -> assertTrue(counts.getOrDefault("WAIT_IN_TRANSIT", 0) >= 1, "WAIT_IN_TRANSIT 一例"),
                () -> assertTrue(counts.getOrDefault("NEED_SUBSTITUTE", 0) >= 1, "NEED_SUBSTITUTE 一例"),
                () -> assertTrue(counts.getOrDefault("ETA_INVALID", 0) >= 1, "ETA 非法一例"));
        // S4 的 detail 必须点名「在途单缺到货日期」。
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> cases = (List<Map<String, Object>>) first.get("cases");
        boolean etaInvalidNamed = cases.stream()
                .filter(c -> "S4 ETA 非法".equals(c.get("case")))
                .flatMap(c -> ((List<Map<String, Object>>) c.get("items")).stream())
                .anyMatch(i -> String.valueOf(i.get("detail")).contains("在途单缺到货日期"));
        assertTrue(etaInvalidNamed, "ETA 非法用例要点名「在途单缺到货日期」");
        assertNotNull(ReasonCode.ETA_INVALID);
        assertNotNull(ReasonCode.NEED_SUBSTITUTE);
        assertNotNull(ReasonCode.WAIT_IN_TRANSIT);
        assertFalse(ReasonCode.ETA_INVALID.hint().isBlank());
    }
}