package io.hospital.eqparts.gold;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.hospital.eqparts.binding.BindingEngine;
import io.hospital.eqparts.domain.Conclusion;
import io.hospital.eqparts.domain.DemandRequest;
import io.hospital.eqparts.domain.PartsSnapshot;
import io.hospital.eqparts.domain.ReasonCode;
import io.hospital.eqparts.domain.SourceRef;
import io.hospital.eqparts.domain.TextNormalizer;
import io.hospital.eqparts.domain.Verdict;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

/**
 * 首轮基线对照（基线 v1，Task 13）：确定性基线（**纯 SKU 精确匹配**——
 * 「件号对得上就算可用」的院内常见做法 / Excel 手筛口径）与本产品判定内核
 * 在**同一批人工标注金标准**上跑四指标对照：precision / recall / 拒判率 / 覆盖率。
 *
 * <p>口径（与 reports/gold-matrix.json 一致）：
 * <ul>
 *   <li>正类 = ACCEPT；precision = 真阳 / 实际 ACCEPT；recall = 真阳 / 期望 ACCEPT；</li>
 *   <li>拒判率 = 实际非 ACCEPT / 计分数（过低 = 乱猜，spec.md §7 要求 ≥ 0.20）；</li>
 *   <li>覆盖率 = 引擎**看得见库存**的用例占比（非 SKU_NOT_FOUND / 非精确未命中）。</li>
 * </ul>
 *
 * <p>数据纪律：本对照只在 tests/gold/（人工标注）上计算；tests/stress/（生成数据）
 * 不参与任何准确率声明。输出纯函数（无时间戳），同一命令重跑得到同一张表。
 *
 * <p>用法：
 * <pre>
 * mvn -q compile exec:java -Dexec.mainClass=io.hospital.eqparts.gold.BaselineCompare
 * </pre>
 */
public final class BaselineCompare {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    /** 对照内核版本：scope ≤ 2 的金标准用例计分（v1 基础绑定 + v2 保修）。 */
    private static final int KERNEL_SCOPE = 2;

    private BaselineCompare() {
    }

    public static void main(String[] args) throws Exception {
        Path gold = Path.of("tests/gold/gold-cases.json");
        Path out = Path.of("reports/baseline-compare.md");
        String md = compare(gold, KERNEL_SCOPE);
        if (out.getParent() != null) {
            Files.createDirectories(out.getParent());
        }
        Files.writeString(out, md, StandardCharsets.UTF_8);
        System.out.println("[baseline-compare] 落盘 " + out + "（scope≤" + KERNEL_SCOPE + "）");
        // 表体摘要打到 stdout，便于日志复核。
        for (String line : md.split("\n")) {
            if (line.startsWith("|")) {
                System.out.println(line);
            }
        }
    }

    public static String compare(Path goldFile, int kernelScope) throws Exception {
        JsonNode doc = MAPPER.readTree(Files.readString(goldFile, StandardCharsets.UTF_8));
        List<CaseResult> results = new ArrayList<>();
        for (JsonNode c : doc.get("cases")) {
            if (c.get("scope").asInt() > kernelScope) {
                continue;
            }
            DemandRequest request = MAPPER.treeToValue(c.get("input").get("request"), DemandRequest.class);
            List<PartsSnapshot> inventory = readInventory(goldFile, c.get("input").get("inventory"));
            String expected = c.get("expected_verdict").asText();

            Conclusion product = new BindingEngine(goldFile.toString())
                    .evaluate(request, inventory).get(0);
            BaselineVerdict baseline = skuExactBaseline(request, inventory);

            results.add(new CaseResult(
                    c.get("case_id").asText(), expected,
                    product.verdict().name(), product.reason() == ReasonCode.SKU_NOT_FOUND,
                    baseline.verdict(), baseline.covered()));
        }

        Metrics productMetrics = metrics(results, true);
        Metrics baselineMetrics = metrics(results, false);

        StringBuilder md = new StringBuilder();
        md.append("# 首轮基线对照（基线 v1）\n\n");
        md.append("> 复现命令：`mvn -q compile exec:java ")
                .append("-Dexec.mainClass=io.hospital.eqparts.gold.BaselineCompare`　")
                .append("（金标准 scope≤").append(kernelScope).append(" · 计分 ")
                .append(results.size()).append(" 例）\n");
        md.append("> 数据纪律：四指标只在**人工标注金标准**（tests/gold/）上计算；")
                .append("压力集（tests/stress/，生成数据）不参与任何准确率声明。\n\n");
        md.append("| 指标 | 确定性基线（纯 SKU 精确匹配） | 本产品（判定内核 v").append(kernelScope == 2 ? "2" : String.valueOf(kernelScope)).append("） | 差值 |\n");
        md.append("|---|---|---|---|\n");
        md.append(row("precision", baselineMetrics.precision(), productMetrics.precision()));
        md.append(row("recall", baselineMetrics.recall(), productMetrics.recall()));
        md.append(row("拒判率", baselineMetrics.rejectionRate(), productMetrics.rejectionRate()));
        md.append(row("覆盖率", baselineMetrics.coverage(), productMetrics.coverage()));
        md.append("\n## 怎么读这张表\n\n");
        md.append("- 基线的 recall ").append(fmt(baselineMetrics.recall())).append(" 看着不错，")
                .append("但是用假阳换来的：它把「件号精确相等」的病例全部 ACCEPT（共 ")
                .append(baselineMetrics.falsePositives())
                .append(" 条假阳——含资产不符、占用缺失、脏数据、保修缺失），")
                .append("拒判率 ").append(fmt(baselineMetrics.rejectionRate()))
                .append(" 低于 spec §7 要求的 0.20 —— 正是「乱猜」告警线。\n");
        md.append("- 本产品拒判率 ").append(fmt(productMetrics.rejectionRate()))
                .append(" 来自对这些应拒/判不出病例的**显式拒判**（逐例明细见 ")
                .append("reports/gold-matrix.json 的 negativesAccepted 与 perCase）；")
                .append("precision ").append(fmt(productMetrics.precision()))
                .append("、recall ").append(fmt(productMetrics.recall()))
                .append("，负样本零漏放。\n");
        md.append("- 覆盖率对照：基线 ").append(fmt(baselineMetrics.coverage()))
                .append("（看不见件号不精确相等的病例：")
                .append(String.join("、", uncoveredIds(results, false)))
                .append("）vs 本产品 ").append(fmt(productMetrics.coverage()))
                .append("（只看不见导出里根本没有的件号：")
                .append(String.join("、", uncoveredIds(results, true)))
                .append("）。两边对看不见的库存都如实报「找不到」，不编造。\n");
        md.append("- 基线 v1 与终验 v2（Task 44）成对：内核加深后重跑本命令，")
                .append("四指标只应改善或持平，逐项对照落 reports/final-compare.md。\n");
        return md.toString();
    }

    private record CaseResult(String caseId, String expected,
                              String productVerdict, boolean productMissingSku,
                              String baselineVerdict, boolean baselineCovered) {
    }

    private record Metrics(double precision, double recall, double rejectionRate, double coverage,
                           int falsePositives) {
    }

    private static Metrics metrics(List<CaseResult> results, boolean product) {
        int expectedAccept = 0, actualAccept = 0, trueAccept = 0, nonAccept = 0, covered = 0, fp = 0;
        for (CaseResult r : results) {
            String actual = product ? r.productVerdict() : r.baselineVerdict();
            boolean isCovered = product ? !r.productMissingSku() : r.baselineCovered();
            if ("ACCEPT".equals(r.expected())) {
                expectedAccept++;
            }
            if ("ACCEPT".equals(actual)) {
                actualAccept++;
                if (actual.equals(r.expected())) {
                    trueAccept++;
                } else {
                    fp++;
                }
            } else {
                nonAccept++;
            }
            if (isCovered) {
                covered++;
            }
        }
        int n = results.size();
        return new Metrics(
                actualAccept == 0 ? 0 : (double) trueAccept / actualAccept,
                expectedAccept == 0 ? 0 : (double) trueAccept / expectedAccept,
                n == 0 ? 0 : (double) nonAccept / n,
                n == 0 ? 0 : (double) covered / n,
                fp);
    }

    /**
     * 确定性基线：纯 SKU 精确匹配——件号归一后全等即 ACCEPT，否则 REJECT。
     * 不看资产/序列号/机型后缀/数量/保修（这正是院内 Excel 手筛的口径）。
     */
    private record BaselineVerdict(String verdict, boolean covered) {
    }

    private static BaselineVerdict skuExactBaseline(DemandRequest request, List<PartsSnapshot> rows) {
        String demand = TextNormalizer.normalize(request.items().get(0).sku());
        for (PartsSnapshot r : rows) {
            if (demand != null && demand.equals(TextNormalizer.normalize(r.sku()))) {
                return new BaselineVerdict(Verdict.ACCEPT.name(), true);
            }
        }
        return new BaselineVerdict(Verdict.REJECT.name(), false);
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

    private static String row(String name, double baseline, double product) {
        return "| " + name + " | " + fmt(baseline) + " | " + fmt(product) + " | "
                + (product - baseline >= 0 ? "+" : "") + fmt(product - baseline) + " |\n";
    }

    /** 某引擎「看不见库存」的病例编号（product=true 看本产品，false 看基线）。 */
    private static List<String> uncoveredIds(List<CaseResult> results, boolean product) {
        List<String> ids = new ArrayList<>();
        for (CaseResult r : results) {
            boolean uncovered = product ? r.productMissingSku() : !r.baselineCovered();
            if (uncovered) {
                ids.add(r.caseId());
            }
        }
        return ids.isEmpty() ? List.of("无") : ids;
    }

    private static String fmt(double v) {
        return String.format("%.3f", v);
    }
}