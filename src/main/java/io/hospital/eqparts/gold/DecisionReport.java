package io.hospital.eqparts.gold;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.hospital.eqparts.binding.BindingEngine;
import io.hospital.eqparts.binding.TransitDecider;
import io.hospital.eqparts.domain.Conclusion;
import io.hospital.eqparts.domain.DemandRequest;
import io.hospital.eqparts.domain.PartsSnapshot;
import io.hospital.eqparts.domain.SourceRef;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 库存决策报告（Task 20）：「现取 / 等在途 / 需替代件」三类决策各一例 +
 * ETA 非法 + 占满拒判 + 多条在途取最早/冲突并列 + 决策与草稿条目一一对应，
 * 落 {@code reports/decisions.json}（机器可读 decision + 依据字段）。
 *
 * <p>纯函数（无时间戳），同一命令重跑得到同一份报告。
 * 用法：
 * <pre>
 * mvn -q compile exec:java -Dexec.mainClass=io.hospital.eqparts.gold.DecisionReport
 * </pre>
 */
public final class DecisionReport {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private DecisionReport() {
    }

    public static void main(String[] args) throws Exception {
        Path out = Path.of("reports/decisions.json");
        Map<String, Object> report = build();
        if (out.getParent() != null) {
            Files.createDirectories(out.getParent());
        }
        Files.writeString(out,
                MAPPER.writerWithDefaultPrettyPrinter().writeValueAsString(report),
                StandardCharsets.UTF_8);
        System.out.println("[decisions] 落盘 " + out + " · 摘要 " + report.get("summary"));
    }

    public static Map<String, Object> build() {
        LocalDate fault = LocalDate.of(2026, 11, 1);
        List<Map<String, Object>> cases = new ArrayList<>();

        // S1 够用 → TAKE_NOW。
        cases.add(scenario("S1 够用现取", row(2, 1, "", fault), item("0088005", 1), fault));
        // S2 不够但在途可等 → WAIT_IN_TRANSIT。
        cases.add(scenario("S2 不够但在途可等", row(1, 0, "2026-11-06", fault),
                item("0088005", 2), fault));
        // S3 无货无在途 → NEED_SUBSTITUTE。
        cases.add(scenario("S3 无货无在途", row(0, 0, "", fault), item("0088005", 1), fault));
        // S4 ETA 非法 → UNRESOLVED 点名「在途单缺到货日期」。
        cases.add(scenario("S4 ETA 非法", row(0, 0, "预计下周", fault), item("0088005", 1), fault));
        // S5 有库存但被占满且无在途 → firm 拒判（STOCK_REJECT）。
        cases.add(scenario("S5 占满拒判", row(2, 2, "", fault), item("0088005", 1), fault));
        // S6 多条在途记录：取最早 ETA；冲突 ETA 并列展示不擅自取一。
        cases.add(scenario("S6 多条在途取最早", row(1, 0, "2026-11-10;2026-11-05", fault),
                item("0088005", 2), fault));
        // S7 一一对应：三件需求 → 三份决策。
        cases.add(multiItemScenario(fault));

        Map<String, Object> summary = new LinkedHashMap<>();
        Map<String, Integer> decisionCounts = new LinkedHashMap<>();
        boolean oneToOne = true;
        for (Map<String, Object> c : cases) {
            @SuppressWarnings("unchecked")
            Map<String, String> decisions = (Map<String, String>) c.get("decisions");
            if (!decisions.isEmpty()) {
                decisions.values().forEach(d -> decisionCounts.merge(d, 1, Integer::sum));
            }
            Integer items = (Integer) c.get("itemCount");
            if (items != null && decisions.size() != items) {
                oneToOne = false;
            }
        }
        summary.put("caseCount", cases.size());
        summary.put("decisionCounts", decisionCounts);
        summary.put("decisionMatchesItemCount", oneToOne);
        summary.put("waitableDays", TransitDecider.WAITABLE_DAYS);
        summary.put("note", "决策与草稿条目一一对应：每个件有且仅有一个决策结论（含不适用）。"
                + "ETA 非法 → UNRESOLVED 并点名「在途单缺到货日期」；"
                + "无货无在途 → NEED_SUBSTITUTE 转替代件兼容判定（Task 17）。");

        Map<String, Object> report = new LinkedHashMap<>();
        report.put("spec", "decisions/v1");
        report.put("cases", cases);
        report.put("summary", summary);
        return report;
    }

    private static DemandRequest.DemandItem item(String sku, int qty) {
        return new DemandRequest.DemandItem(sku, qty);
    }

    private static PartsSnapshot row(int onHand, int reserved, String eta, LocalDate fault) {
        return new PartsSnapshot("WO-EXAMPLE-001", "EQ-EXAMPLE-001", "BS-200", "A",
                "SN-EXAMPLE-001", "0088005", onHand, reserved, eta,
                "城东库·A区·1号架", "2026-01-01", "2026-12-31", "示例医疗", "HT-EXAMPLE-001",
                SourceRef.fileCell("decisions-report", "备件库存", 3, "备件料号", "0088005"));
    }

    private static Map<String, Object> scenario(String name, PartsSnapshot row,
                                                DemandRequest.DemandItem item, LocalDate fault) {
        DemandRequest request = new DemandRequest("WO-EXAMPLE-001", "EQ-EXAMPLE-001",
                "SN-EXAMPLE-001", "BS-200", "A", fault.toString(), List.of(item));
        return runCase(name, request, List.of(row));
    }

    private static Map<String, Object> multiItemScenario(LocalDate fault) {
        DemandRequest request = new DemandRequest("WO-EXAMPLE-001", "EQ-EXAMPLE-001",
                "SN-EXAMPLE-001", "BS-200", "A", fault.toString(),
                List.of(item("0088005", 1), item("0088006", 2), item("0088007", 1)));
        List<PartsSnapshot> rows = List.of(
                withSku(row(2, 1, "", fault), "0088005"),
                withSku(row(1, 0, "2026-11-06", fault), "0088006"),
                withSku(row(0, 0, "", fault), "0088007"));
        return runCase("S7 三件一一对应", request, rows);
    }

    private static PartsSnapshot withSku(PartsSnapshot base, String sku) {
        SourceRef ref = SourceRef.fileCell("decisions-report", "备件库存", 3, "备件料号", sku);
        return new PartsSnapshot(base.woNo(), base.assetNo(), base.model(), base.suffix(),
                base.serialNo(), sku, base.onHand(), base.reserved(), base.inTransitEta(),
                base.location(), base.warrantyFrom(), base.warrantyTo(), base.vendor(),
                base.contractNo(), ref);
    }

    private static Map<String, Object> runCase(String name, DemandRequest request,
                                               List<PartsSnapshot> rows) {
        BindingEngine.EvaluationResult result =
                new BindingEngine("decisions-report").evaluateWithDecisions(request, rows);

        Map<String, Object> m = new LinkedHashMap<>();
        m.put("case", name);
        m.put("itemCount", request.items().size());
        List<Map<String, Object>> perItem = new ArrayList<>();
        Map<String, String> decisions = new LinkedHashMap<>();
        for (int i = 0; i < result.conclusions().size(); i++) {
            Conclusion c = result.conclusions().get(i);
            String sku = c.sku();
            TransitDecider.Result d = result.decisions().get(sku);
            decisions.put(sku, d == null ? "MISSING" : d.decision().name());
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("sku", sku);
            row.put("verdict", c.verdict().name());
            row.put("verdictZh", c.verdict().zh());
            row.put("reason", c.reason().name());
            row.put("decision", d == null ? null : d.decision().name());
            row.put("decisionZh", d == null ? null : d.decision().zh());
            row.put("detail", c.detail());
            row.put("basis", d == null ? List.of() : d.basis());
            row.put("etas", d == null ? List.of() : d.etas());
            row.put("evidenceCount", c.evidenceRefs().size());
            perItem.add(row);
        }
        m.put("items", perItem);
        m.put("decisions", decisions);
        return m;
    }
}