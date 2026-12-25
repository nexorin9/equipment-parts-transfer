package io.hospital.eqparts;

import io.hospital.eqparts.binding.WarrantyEvaluator;
import io.hospital.eqparts.binding.WarrantyPolicy;
import io.hospital.eqparts.domain.Conclusion;
import io.hospital.eqparts.domain.PartsSnapshot;
import io.hospital.eqparts.domain.ReasonCode;
import io.hospital.eqparts.domain.SourceRef;
import io.hospital.eqparts.gold.WarrantyReport;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 保修三档判定验收（Task 18，binding v4）：三档齐全 + 剩余天数 + 置信度 +
 * 保外成本区间（带来源与「估算」标注）+ §13 写回联动 + 四条边界用例。
 */
class WarrantyEvaluatorTest {

    private static PartsSnapshot row(String from, String to, String vendor) {
        return new PartsSnapshot("WO-1", "EQ-1", "BS-200", "A", "SN-1", "0088005",
                2, 1, "", "城东库", from, to, vendor, "HT-1",
                SourceRef.jsonField("warranty-test", "备件料号", "0088005"));
    }

    @Test
    @DisplayName("保内：故障日在区间内且剩余 > 30 天，置信度高")
    void inWarranty() {
        WarrantyEvaluator.Result r = WarrantyEvaluator.evaluate(
                "2026-11-20", row("2026-01-01", "2027-02-28", "示例医疗"), null, null);
        assertAll(
                () -> assertEquals(WarrantyEvaluator.Tier.IN_WARRANTY, r.tier()),
                () -> assertEquals(100, r.remainingDays()),
                () -> assertTrue(r.confidence().startsWith("高"), r.confidence()),
                () -> assertTrue(r.detail().contains("剩余 100 天"), r.detail()),
                () -> assertNull(r.costRange(), "保内不给成本区间"));
    }

    @Test
    @DisplayName("临界：剩余 ≤ 30 天，置信度中；31 天仍是保内（边界精确）")
    void criticalBoundary() {
        WarrantyEvaluator.Result critical = WarrantyEvaluator.evaluate(
                "2026-11-01", row("2026-01-01", "2026-11-30", "示例医疗"), null, null);
        // 2026-11-01 → 2026-11-30 剩余 29 天 ≤ 30 → 临界
        WarrantyEvaluator.Result edge30 = WarrantyEvaluator.evaluate(
                "2026-11-01", row("2026-01-01", "2026-12-01", "示例医疗"), null, null);
        // 剩余 30 天 → 临界（≤ 30）
        WarrantyEvaluator.Result edge31 = WarrantyEvaluator.evaluate(
                "2026-11-01", row("2026-01-01", "2026-12-02", "示例医疗"), null, null);
        // 剩余 31 天 → 保内
        assertAll(
                () -> assertEquals(WarrantyEvaluator.Tier.CRITICAL, critical.tier()),
                () -> assertTrue(critical.confidence().startsWith("中"), critical.confidence()),
                () -> assertTrue(critical.detail().contains("临界"), critical.detail()),
                () -> assertEquals(WarrantyEvaluator.Tier.CRITICAL, edge30.tier()),
                () -> assertEquals(30, edge30.remainingDays()),
                () -> assertEquals(WarrantyEvaluator.Tier.IN_WARRANTY, edge31.tier()),
                () -> assertEquals(31, edge31.remainingDays()));
    }

    @Test
    @DisplayName("保外：置信度低；成本区间带取数来源与「估算 · 供人工参考」标注")
    void outOfWarrantyWithCostRange() {
        WarrantyEvaluator.CostRange cost = WarrantyEvaluator.estimateCost(
                1200.0, List.of(1100.0, 1300.0, 1250.0));
        WarrantyEvaluator.Result r = WarrantyEvaluator.evaluate(
                "2026-11-01", row("2025-01-01", "2025-12-31", "示例医疗"), null, cost);
        assertAll(
                () -> assertEquals(WarrantyEvaluator.Tier.OUT_OF_WARRANTY, r.tier()),
                () -> assertTrue(r.confidence().startsWith("低"), r.confidence()),
                () -> assertNotNull(r.costRange()),
                () -> assertTrue(r.costRange().source().contains("备件目录价 1200"), r.costRange().source()),
                () -> assertTrue(r.costRange().source().contains("历史领用均价"), r.costRange().source()),
                () -> assertEquals("估算 · 供人工参考", r.costRange().note()),
                () -> assertTrue(r.detail().contains("成本区间"), r.detail()));
    }

    @Test
    @DisplayName("保外无目录价/领用历史：成本区间不给，不编造")
    void outOfWarrantyWithoutCostData() {
        WarrantyEvaluator.Result r = WarrantyEvaluator.evaluate(
                "2026-11-01", row("2025-01-01", "2025-12-31", "示例医疗"), null, null);
        assertAll(
                () -> assertEquals(WarrantyEvaluator.Tier.OUT_OF_WARRANTY, r.tier()),
                () -> assertNull(r.costRange()),
                () -> assertTrue(r.detail().contains("不编造"), r.detail()));
        assertNull(WarrantyEvaluator.estimateCost(null, List.of()));
    }

    @Test
    @DisplayName("边界：保修起止缺失 → 判不了并点名缺哪个字段")
    void missingWarrantyRange() {
        WarrantyEvaluator.Result noFrom = WarrantyEvaluator.evaluate(
                "2026-11-01", row("", "2026-12-31", "示例医疗"), null, null);
        WarrantyEvaluator.Result noTo = WarrantyEvaluator.evaluate(
                "2026-11-01", row("2026-01-01", "", "示例医疗"), null, null);
        assertAll(
                () -> assertEquals(WarrantyEvaluator.Tier.UNDETERMINED, noFrom.tier()),
                () -> assertTrue(noFrom.missingFields().contains("warrantyFrom")),
                () -> assertEquals(WarrantyEvaluator.Tier.UNDETERMINED, noTo.tier()),
                () -> assertTrue(noTo.missingFields().contains("warrantyTo")));
    }

    @Test
    @DisplayName("边界：厂商缺失或不匹配承保名单 → 判不了")
    void vendorMissingOrMismatch() {
        WarrantyEvaluator.Result noVendor = WarrantyEvaluator.evaluate(
                "2026-11-01", row("2026-01-01", "2026-12-31", ""), null, null);
        WarrantyEvaluator.Result mismatch = WarrantyEvaluator.evaluate(
                "2026-11-01", row("2026-01-01", "2026-12-31", "别家医疗"),
                List.of("示例医疗"), null);
        assertAll(
                () -> assertEquals(WarrantyEvaluator.Tier.UNDETERMINED, noVendor.tier()),
                () -> assertTrue(noVendor.missingFields().contains("vendor")),
                () -> assertEquals(WarrantyEvaluator.Tier.UNDETERMINED, mismatch.tier()),
                () -> assertTrue(mismatch.detail().contains("厂商不匹配"), mismatch.detail()));
    }

    @Test
    @DisplayName("边界：跨年保修区间解析正确；故障日非法 → 判不了")
    void crossYearAndInvalidFaultDate() {
        WarrantyEvaluator.Result crossYear = WarrantyEvaluator.evaluate(
                "2026-11-01", row("2025-06-01", "2027-05-31", "示例医疗"), null, null);
        WarrantyEvaluator.Result badFault = WarrantyEvaluator.evaluate(
                "不是日期", row("2025-06-01", "2027-05-31", "示例医疗"), null, null);
        WarrantyEvaluator.Result noFault = WarrantyEvaluator.evaluate(
                "", row("2025-06-01", "2027-05-31", "示例医疗"), null, null);
        assertAll(
                () -> assertEquals(WarrantyEvaluator.Tier.IN_WARRANTY, crossYear.tier()),
                () -> assertTrue(crossYear.detail().contains("2025-06-01"), crossYear.detail()),
                () -> assertEquals(WarrantyEvaluator.Tier.UNDETERMINED, badFault.tier()),
                () -> assertTrue(badFault.missingFields().contains("faultDate")),
                () -> assertEquals(WarrantyEvaluator.Tier.UNDETERMINED, noFault.tier()));
    }

    @Test
    @DisplayName("§13 联动：口径未核定 → 可写回清单恒空；核定后保外仍不进")
    void writebackLinkage() {
        List<Conclusion> conclusions = List.of(
                Conclusion.accepted("0088005", 1, "保内", List.of(), 1,
                        "保内", "经验推断", null, "城东库"),
                Conclusion.accepted("0088006", 1, "保外", List.of(), 1,
                        "保外", "经验推断", null, "城东库"),
                Conclusion.unresolved("0088007", 1, ReasonCode.WARRANTY_RANGE_MISSING,
                        "判不了", List.of("warrantyFrom"), List.of(), List.of()));

        WarrantyPolicy unconfirmed = new WarrantyPolicy(false);
        assertAll(
                () -> assertEquals(0, unconfirmed.autoWritable(conclusions).size(),
                        "口径未核定：可写回清单恒空"),
                () -> assertEquals(3, unconfirmed.manualConfirmation(conclusions).size(),
                        "全部进人工确认清单"),
                () -> assertTrue(unconfirmed.explanation().contains("待医学装备科核定")));

        WarrantyPolicy confirmed = new WarrantyPolicy(true);
        List<Conclusion> writable = confirmed.autoWritable(conclusions);
        assertAll(
                () -> assertEquals(1, writable.size()),
                () -> assertEquals("0088005", writable.get(0).sku(), "保内可写回"),
                () -> assertTrue(confirmed.manualConfirmation(conclusions).stream()
                        .anyMatch(c -> c.sku().equals("0088006")), "保外永远人工二次确认"));
    }

    @Test
    @DisplayName("reports/warranty.json：四类用例 + 三档齐全 + 成本区间 + 联动落盘可重跑")
    void warrantyReportIsWritten() throws Exception {
        Map<String, Object> first = WarrantyReport.build();
        Map<String, Object> second = WarrantyReport.build();
        ObjectMapper mapper = new ObjectMapper();
        assertEquals(mapper.writeValueAsString(first), mapper.writeValueAsString(second),
                "重跑必须一致（无时间戳）");

        Path out = Path.of("reports/warranty.json");
        Files.createDirectories(out.getParent());
        Files.writeString(out, mapper.writerWithDefaultPrettyPrinter().writeValueAsString(first),
                StandardCharsets.UTF_8);
        assertTrue(Files.exists(out));

        @SuppressWarnings("unchecked")
        Map<String, Object> linkage = (Map<String, Object>) first.get("writebackLinkage");
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> cases = (List<Map<String, Object>>) first.get("cases");
        assertAll(
                () -> assertEquals(0, linkage.get("autoWritableCount"),
                        "口径未核定：可写回清单恒空"),
                () -> assertTrue(cases.size() >= 6),
                () -> assertTrue(cases.stream().anyMatch(c -> "临界".equals(c.get("tierZh")))),
                () -> assertTrue(cases.stream().anyMatch(c -> "保外".equals(c.get("tierZh")))),
                () -> assertTrue(cases.stream().anyMatch(c -> "保内".equals(c.get("tierZh")))),
                () -> assertTrue(cases.stream().anyMatch(c -> "保修判不了".equals(c.get("tierZh")))),
                () -> assertTrue(cases.stream().anyMatch(c -> c.get("costRange") != null),
                        "保外成本区间要带来源与估算标注"));
    }
}