package io.hospital.eqparts;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.hospital.eqparts.binding.BindingEngine;
import io.hospital.eqparts.binding.RejectTaxonomy;
import io.hospital.eqparts.domain.Conclusion;
import io.hospital.eqparts.domain.DemandRequest;
import io.hospital.eqparts.domain.PartsSnapshot;
import io.hospital.eqparts.domain.ReasonCode;
import io.hospital.eqparts.domain.SourceRef;
import io.hospital.eqparts.gold.RejectStatsReport;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 拒判分类学验收（Task 22，binding v8）：每码带中文原因 + 处置建议 + 责任岗位 +
 * 窗口文案；多码并存优先级（缺字段优先于歧义，只报首要原因）；
 * 金标准负样例对任务点名八族的覆盖；reports/reject-stats.json 落盘可重跑。
 */
class RejectTaxonomyTest {

    private static PartsSnapshot row(String sku, Integer onHand, Integer reserved, int lineNo) {
        return new PartsSnapshot("WO-1", "EQ-1", "BS-200", "A", "SN-1", sku,
                onHand, reserved, "", "城东库·A区" + lineNo + "号架", "2026-01-01", "2026-12-31",
                "示例医疗", "HT-1",
                SourceRef.fileCell("taxonomy-test.xlsx", "备件库存", lineNo, "备件料号", sku));
    }

    @Test
    @DisplayName("分类学全表：每个拒判码都登记，且带中文原因/处置建议/责任岗位/窗口文案")
    void everyReasonCodeIsRegistered() {
        for (ReasonCode code : ReasonCode.values()) {
            RejectTaxonomy.Entry e = RejectTaxonomy.forReason(code);
            assertAll(
                    () -> assertNotNull(e.category(), code + " 缺分类族"),
                    () -> assertFalse(e.categoryZh().isBlank(), code + " 缺族中文名"),
                    () -> assertFalse(e.reasonZh().isBlank(), code + " 缺中文原因"),
                    () -> assertFalse(e.handlingHint().isBlank(), code + " 缺处置建议"),
                    () -> assertFalse(e.owner().isBlank(), code + " 缺责任岗位"),
                    () -> assertFalse(e.windowLabel().isBlank(), code + " 缺窗口文案"),
                    () -> assertFalse(e.windowLabel().contains(code.name()),
                            code + " 窗口文案不得使用研发黑话：" + e.windowLabel()));
        }
        assertTrue(RejectTaxonomy.size() >= ReasonCode.values().length,
                "分类学表应覆盖全部拒判码");
    }

    @Test
    @DisplayName("多码并存优先级：缺字段优先于歧义；同一条件下只报首要原因")
    void priorityMissingFieldBeatsAmbiguity() {
        // 缺字段（MISSING_FIELD 族）优先于歧义（AMBIGUOUS 族）。
        assertEquals(ReasonCode.RESERVED_MISSING,
                RejectTaxonomy.primary(ReasonCode.AMBIGUOUS_SKU, ReasonCode.RESERVED_MISSING));
        assertEquals(ReasonCode.MISSING_ON_HAND,
                RejectTaxonomy.primary(ReasonCode.AMBIGUOUS_SKU, ReasonCode.MISSING_ON_HAND));
        // 族优先级序：MISSING_FIELD 在 AMBIGUOUS 之前。
        assertTrue(RejectTaxonomy.PRIORITY.indexOf("MISSING_FIELD")
                < RejectTaxonomy.PRIORITY.indexOf("AMBIGUOUS"));
        // 取数失败优先于在途可等。
        assertEquals(ReasonCode.NOT_FETCHED,
                RejectTaxonomy.primary(ReasonCode.WAIT_IN_TRANSIT, ReasonCode.NOT_FETCHED));
    }

    @Test
    @DisplayName("引擎集成：候选行缺字段 + 多候选并存 → 只报首要原因（缺字段），候选明细不丢")
    void engineReportsPrimaryReasonOnly() {
        DemandRequest request = new DemandRequest("WO-1", "EQ-1", "SN-1", "BS-200", "A",
                "2026-11-01", List.of(new DemandRequest.DemandItem("0088005", 1)));
        List<PartsSnapshot> rows = List.of(
                row("0088005", 2, 1, 3),
                row("0088005", 1, null, 4)); // 第二候选缺占用量
        Conclusion c = new BindingEngine("taxonomy-test").evaluate(request, rows).get(0);
        assertAll(
                () -> assertEquals(ReasonCode.RESERVED_MISSING, c.reason(),
                        "缺字段优先于歧义：首要原因是占用量缺失，不是 AMBIGUOUS_SKU"),
                () -> assertTrue(c.detail().contains("缺字段优先于歧义"), c.detail()),
                () -> assertTrue(c.detail().contains("第 4 行"), "候选定位不丢：" + c.detail()),
                () -> assertTrue(c.missingFields().contains("reserved")),
                () -> assertTrue(c.evidenceRefs().size() >= 2, "两个候选的出处都要在"));
    }

    @Test
    @DisplayName("纯歧义（候选行字段齐全）→ 仍报 AMBIGUOUS_SKU 并列候选")
    void pureAmbiguityStillReported() {
        DemandRequest request = new DemandRequest("WO-1", "EQ-1", "SN-1", "BS-200", "A",
                "2026-11-01", List.of(new DemandRequest.DemandItem("0088005", 1)));
        List<PartsSnapshot> rows = List.of(
                row("0088005", 2, 1, 3),
                row("0088005", 1, 0, 4));
        Conclusion c = new BindingEngine("taxonomy-test").evaluate(request, rows).get(0);
        assertAll(
                () -> assertEquals(ReasonCode.AMBIGUOUS_SKU, c.reason()),
                () -> assertTrue(c.detail().contains("人工选型"), c.detail()));
    }

    @Test
    @DisplayName("reject-stats.json：任务点名八族各有金标准负样例命中，落盘可重跑")
    void rejectStatsCoversRequiredFamilies() throws Exception {
        Path gold = Path.of("tests/gold/gold-cases.json");
        Map<String, Object> first = RejectStatsReport.build(gold);
        Map<String, Object> second = RejectStatsReport.build(gold);
        ObjectMapper mapper = new ObjectMapper();
        assertEquals(mapper.writeValueAsString(first), mapper.writeValueAsString(second),
                "重跑必须一致（无时间戳）");

        Path out = Path.of("reports/reject-stats.json");
        Files.createDirectories(out.getParent());
        Files.writeString(out, mapper.writerWithDefaultPrettyPrinter().writeValueAsString(first),
                StandardCharsets.UTF_8);
        assertTrue(Files.exists(out));

        @SuppressWarnings("unchecked")
        Map<String, Integer> coverage = (Map<String, Integer>) first.get("requiredFamilyCoverage");
        List<String> required = List.of("MISSING_FIELD", "BINDING_MISMATCH", "AMBIGUOUS",
                "DIRTY_DATA", "STOCK_CONFLICT", "NO_STOCK", "ETA_INVALID",
                "UNVERIFIED_COMPAT", "WARRANTY_UNKNOWN");
        for (String family : required) {
            assertTrue(coverage.getOrDefault(family, 0) >= 1,
                    "族 " + family + " 必须至少一条金标准负样例命中，实际 "
                            + coverage.get(family));
        }
        assertTrue((int) first.get("totalRejections") >= 25,
                "拒判总数应 ≥ 25（负样本规模），实际 " + first.get("totalRejections"));

        // 分类族明细：计数 + 占比 + 命中样例编号齐备。
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> taxonomy = (List<Map<String, Object>>) first.get("taxonomy");
        for (Map<String, Object> row : taxonomy) {
            assertAll(
                    () -> assertNotNull(row.get("owner"), "缺责任岗位"),
                    () -> assertNotNull(row.get("handlingHint"), "缺处置建议"),
                    () -> assertNotNull(row.get("windowLabel"), "缺窗口文案"),
                    () -> assertTrue(((Number) row.get("count")).intValue() >= 0));
        }
        @SuppressWarnings("unchecked")
        Map<String, Object> missingFieldRow = taxonomy.stream()
                .filter(r -> "MISSING_FIELD".equals(r.get("category"))).findFirst().orElseThrow();
        @SuppressWarnings("unchecked")
        List<String> cases = (List<String>) missingFieldRow.get("goldNegativeCases");
        assertTrue(cases.contains("GOLD-N08") && cases.contains("GOLD-N09"),
                "缺字段族应命中 GOLD-N08/N09：" + cases);
        System.out.println("[reject-stats] 拒判总数 " + first.get("totalRejections")
                + " · 族覆盖 " + coverage);
    }
}