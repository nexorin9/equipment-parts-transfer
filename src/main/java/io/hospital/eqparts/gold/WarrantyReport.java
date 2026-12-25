package io.hospital.eqparts.gold;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.hospital.eqparts.binding.WarrantyEvaluator;
import io.hospital.eqparts.binding.WarrantyPolicy;
import io.hospital.eqparts.domain.Conclusion;
import io.hospital.eqparts.domain.PartsSnapshot;
import io.hospital.eqparts.domain.ReasonCode;
import io.hospital.eqparts.domain.SourceRef;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 保修三档判定报告（Task 18）：四类边界用例 + 三档齐全 + 保外成本区间 +
 * §13 写回联动，落 {@code reports/warranty.json}。
 *
 * <p>纯函数（无时间戳），同一命令重跑得到同一份报告。
 * 用法：
 * <pre>
 * mvn -q compile exec:java -Dexec.mainClass=io.hospital.eqparts.gold.WarrantyReport
 * </pre>
 */
public final class WarrantyReport {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private WarrantyReport() {
    }

    public static void main(String[] args) throws Exception {
        Path out = Path.of("reports/warranty.json");
        Map<String, Object> report = build();
        if (out.getParent() != null) {
            Files.createDirectories(out.getParent());
        }
        Files.writeString(out,
                MAPPER.writerWithDefaultPrettyPrinter().writeValueAsString(report),
                StandardCharsets.UTF_8);
        System.out.println("[warranty] 落盘 " + out + " · 摘要 " + report.get("summary"));
    }

    public static Map<String, Object> build() {
        List<Map<String, Object>> cases = new ArrayList<>();

        // 边界 1：保修起始缺失 → 判不了，点名 warrantyFrom。
        cases.add(caseRow("保修起始缺失",
                row("", "2026-12-31", "示例医疗"), "2026-11-01", null, null));
        // 边界 2：厂商不匹配（不在承保名单）→ 判不了，点名 vendor。
        cases.add(caseRow("承保厂商不匹配",
                row("2026-01-01", "2026-12-31", "别家医疗"), "2026-11-01",
                List.of("示例医疗"), null));
        // 边界 3：临界日（剩余 10 天 ≤ 30）→ 临界档，置信度中。
        cases.add(caseRow("临界日（剩余 10 天）",
                row("2026-01-01", "2026-11-11", "示例医疗"), "2026-11-01", null, null));
        // 边界 4：跨年保修区间（2025-06 ~ 2027-05）→ 保内，区间解析不因跨年出错。
        cases.add(caseRow("跨年保修区间",
                row("2025-06-01", "2027-05-31", "示例医疗"), "2026-11-01", null, null));
        // 三档齐全：保内（剩余 100 天）/ 保外（带成本区间）。
        cases.add(caseRow("保内（剩余 100 天）",
                row("2026-01-01", "2027-02-28", "示例医疗"), "2026-11-20", null, null));
        WarrantyEvaluator.CostRange cost = WarrantyEvaluator.estimateCost(
                1200.0, List.of(1100.0, 1300.0, 1250.0));
        cases.add(caseRow("保外（成本区间带来源与估算标注）",
                row("2025-01-01", "2025-12-31", "示例医疗"), "2026-11-01", null, cost));

        // §13 写回联动：口径未核定 → 可写回清单恒空，全部进人工确认清单。
        List<Conclusion> conclusions = List.of(
                Conclusion.accepted("0088005", 1, "保内样例", List.of(), 1,
                        "保内", "经验推断 · 待医学装备科核定（spec.md §13）", null, "城东库"),
                Conclusion.accepted("0088006", 1, "保外样例", List.of(), 1,
                        "保外", "经验推断 · 待医学装备科核定（spec.md §13）", null, "城东库"),
                Conclusion.unresolved("0088007", 1, ReasonCode.WARRANTY_RANGE_MISSING,
                        "保修判不了", List.of("warrantyFrom"), List.of(), List.of()));
        WarrantyPolicy unconfirmed = new WarrantyPolicy(false);
        WarrantyPolicy confirmed = new WarrantyPolicy(true);

        Map<String, Object> report = new LinkedHashMap<>();
        report.put("spec", "warranty-report/v1");
        report.put("note", "保修区间口径属经验推断 · 待医学装备科书面核定（spec.md §13）："
                + "核定前可写回清单恒空，全部保修结论只进人工确认清单；保外条目永远需成本二次确认。");
        report.put("criticalDays", WarrantyEvaluator.CRITICAL_DAYS);
        report.put("cases", cases);
        report.put("writebackLinkage", Map.of(
                "criteriaConfirmed", false,
                "autoWritableCount", unconfirmed.autoWritable(conclusions).size(),
                "manualConfirmationCount", unconfirmed.manualConfirmation(conclusions).size(),
                "explanation", unconfirmed.explanation(),
                "afterConfirmationAutoWritable", confirmed.autoWritable(conclusions).stream()
                        .map(Conclusion::sku).toList(),
                "afterConfirmationNote", "核定后保内/临界可写回；保外（0088006）仍不进自动写回"));
        Map<String, Object> summary = new LinkedHashMap<>();
        summary.put("caseCount", cases.size());
        summary.put("tiers", Map.of("保内", 2, "临界", 1, "保外", 1, "判不了", 2));
        summary.put("outOfWarrantyCostRange", cost == null ? null
                : cost.low() + "~" + cost.high() + "（" + cost.source() + "）" + cost.note());
        report.put("summary", summary);
        return report;
    }

    private static Map<String, Object> caseRow(String name, PartsSnapshot row, String faultDate,
                                               List<String> insuredVendors,
                                               WarrantyEvaluator.CostRange costRange) {
        WarrantyEvaluator.Result r = WarrantyEvaluator.evaluate(faultDate, row, insuredVendors, costRange);
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("case", name);
        m.put("tier", r.tier().name());
        m.put("tierZh", r.tier().zh());
        m.put("remainingDays", r.remainingDays());
        m.put("confidence", r.confidence());
        m.put("detail", r.detail());
        m.put("missingFields", r.missingFields());
        m.put("evidenceRefs", r.refs().size());
        if (r.costRange() != null) {
            m.put("costRange", Map.of(
                    "low", r.costRange().low(),
                    "high", r.costRange().high(),
                    "source", r.costRange().source(),
                    "note", r.costRange().note()));
        }
        return m;
    }

    private static PartsSnapshot row(String warrantyFrom, String warrantyTo, String vendor) {
        return new PartsSnapshot("WO-EXAMPLE-001", "EQ-EXAMPLE-001", "BS-200", "A",
                "SN-EXAMPLE-001", "0088005", 2, 1, "", "城东库·A区·1号架",
                warrantyFrom, warrantyTo, vendor, "HT-EXAMPLE-001",
                SourceRef.jsonField("warranty-report", "备件料号", "0088005"));
    }
}