package io.hospital.eqparts.gold;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.hospital.eqparts.binding.BindingEngine;
import io.hospital.eqparts.binding.RejectTaxonomy;
import io.hospital.eqparts.domain.Conclusion;
import io.hospital.eqparts.domain.DemandRequest;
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
 * 拒判分布统计（Task 22）：金标准全量用例跑判定内核，拒判（REJECT + UNRESOLVED）
 * 按分类族聚合，落 {@code reports/reject-stats.json}：各拒判码计数与占比 +
 * 中文原因 + 处置建议 + 责任岗位 + 窗口文案 + 命中的金标准负样例编号。
 *
 * <p>纯函数（无时间戳），同一命令重跑得到同一份报告。
 * 用法：
 * <pre>
 * mvn -q compile exec:java -Dexec.mainClass=io.hospital.eqparts.gold.RejectStatsReport
 * </pre>
 */
public final class RejectStatsReport {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private RejectStatsReport() {
    }

    public static void main(String[] args) throws Exception {
        Path out = Path.of("reports/reject-stats.json");
        Map<String, Object> report = build(Path.of("tests/gold/gold-cases.json"));
        if (out.getParent() != null) {
            Files.createDirectories(out.getParent());
        }
        Files.writeString(out,
                MAPPER.writerWithDefaultPrettyPrinter().writeValueAsString(report),
                StandardCharsets.UTF_8);
        System.out.println("[reject-stats] 落盘 " + out + " · 拒判总数 "
                + report.get("totalRejections"));
    }

    public static Map<String, Object> build(Path goldFile) throws Exception {
        JsonNode doc = MAPPER.readTree(Files.readString(goldFile, StandardCharsets.UTF_8));

        Map<String, Integer> categoryCounts = new LinkedHashMap<>();
        Map<String, List<String>> categoryCases = new LinkedHashMap<>();
        Map<String, Integer> reasonCounts = new LinkedHashMap<>();
        int totalRejections = 0;
        int totalCases = 0;

        for (JsonNode c : doc.get("cases")) {
            totalCases++;
            DemandRequest request =
                    MAPPER.treeToValue(c.get("input").get("request"), DemandRequest.class);
            List<PartsSnapshot> inventory = readInventory(goldFile, c.get("input").get("inventory"));
            io.hospital.eqparts.binding.AlternativeMatrix matrix =
                    GoldMatrixRunner.readAlternatives(c.get("input").get("alternatives"));
            Map<String, List<io.hospital.eqparts.binding.StockConflictChecker.StockReading>>
                    sources = readStockSources(c);
            Conclusion conclusion = new BindingEngine(goldFile.toString(), matrix, sources)
                    .evaluate(request, inventory).get(0);
            if (conclusion.verdict() == io.hospital.eqparts.domain.Verdict.ACCEPT) {
                continue;
            }
            totalRejections++;
            String category = RejectTaxonomy.categoryOf(conclusion.reason());
            categoryCounts.merge(category, 1, Integer::sum);
            categoryCases.computeIfAbsent(category, k -> new ArrayList<>())
                    .add(c.get("case_id").asText());
            reasonCounts.merge(conclusion.reason().name(), 1, Integer::sum);
        }

        // 分类族明细（含中文原因/处置建议/责任岗位/窗口文案/命中负样例）。
        List<Map<String, Object>> taxonomy = new ArrayList<>();
        for (RejectTaxonomy.Entry e : RejectTaxonomy.allSorted()) {
            if ("ACCEPTED".equals(e.category())) {
                continue;
            }
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("category", e.category());
            row.put("categoryZh", e.categoryZh());
            row.put("reasonCode", e.reasonCode());
            row.put("reasonZh", e.reasonZh());
            row.put("handlingHint", e.handlingHint());
            row.put("owner", e.owner());
            row.put("windowLabel", e.windowLabel());
            row.put("count", categoryCounts.getOrDefault(e.category(), 0));
            row.put("ratio", totalRejections == 0 ? 0.0
                    : Math.round(categoryCounts.getOrDefault(e.category(), 0)
                            * 10000.0 / totalRejections) / 10000.0);
            row.put("goldNegativeCases", categoryCases.getOrDefault(e.category(), List.of()));
            taxonomy.add(row);
        }

        // 任务点名的八族必须各有金标准负样例命中（TOOL_FAILED / IN_TRANSIT
        // 发生在取数/决策环节，金标准无负样例，报告如实标注 0 与说明）。
        List<String> requiredFamilies = List.of("MISSING_FIELD", "BINDING_MISMATCH", "AMBIGUOUS",
                "DIRTY_DATA", "STOCK_CONFLICT", "NO_STOCK", "ETA_INVALID",
                "UNVERIFIED_COMPAT", "WARRANTY_UNKNOWN");
        Map<String, Object> coverage = new LinkedHashMap<>();
        for (String family : requiredFamilies) {
            coverage.put(family, categoryCounts.getOrDefault(family, 0));
        }

        Map<String, Object> report = new LinkedHashMap<>();
        report.put("spec", "reject-stats/v1");
        report.put("note", "拒判分布按分类族聚合；每族带中文原因 + 处置建议 + 责任岗位 + 窗口文案。"
                + "多码并存优先级见 priority（缺字段优先于歧义），同一条件下只报首要原因。"
                + "TOOL_FAILED / IN_TRANSIT 两族金标准暂无负样例（取数失败由 AgentLoopTest 覆盖、"
                + "在途可等由 TransitDeciderTest 覆盖），计数如实为 0。");
        report.put("totalCases", totalCases);
        report.put("totalRejections", totalRejections);
        report.put("priority", RejectTaxonomy.PRIORITY);
        report.put("taxonomy", taxonomy);
        report.put("reasonCounts", reasonCounts);
        report.put("requiredFamilyCoverage", coverage);
        return report;
    }

    /** 三源读数（与 GoldMatrixRunner.readStockSources 同口径，供本报告独立运行）。 */
    private static Map<String, List<io.hospital.eqparts.binding.StockConflictChecker.StockReading>>
            readStockSources(JsonNode caseNode) {
        return GoldMatrixRunner.readStockSources(caseNode.get("input").get("sources"),
                caseNode.get("input").get("request").get("items").get(0).get("sku").asText());
    }

    private static List<PartsSnapshot> readInventory(Path goldFile, JsonNode inventory) throws Exception {
        List<PartsSnapshot> rows = new ArrayList<>();
        int i = 0;
        for (JsonNode node : inventory) {
            PartsSnapshot base = MAPPER.treeToValue(node, PartsSnapshot.class);
            SourceRef ref = SourceRef.fileCell(goldFile.toString(), "gold", i + 1, "备件料号", base.sku());
            rows.add(new PartsSnapshot(
                    base.woNo(), base.assetNo(), base.model(), base.suffix(), base.serialNo(),
                    base.sku(), base.onHand(), base.reserved(), base.inTransitEta(), base.location(),
                    base.warrantyFrom(), base.warrantyTo(), base.vendor(), base.contractNo(), ref));
            i++;
        }
        return rows;
    }
}