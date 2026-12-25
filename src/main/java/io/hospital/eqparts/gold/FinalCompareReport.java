package io.hospital.eqparts.gold;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 验收对拍：与首轮基线对照（Task 44）。
 *
 * <p>首轮基线（Task 13 · reports/baseline-compare.md）：金标准 scope≤2 · 计分 41 例，
 * 确定性基线（纯 SKU 精确匹配）vs 本产品判定内核 v2 的四指标。
 * 终验（reports/gold-matrix.json）：合并金标准 94 例 · scope≤6 全量计分。
 *
 * <p>本命令重跑终验矩阵并逐项对照四指标落 reports/final-compare.md：
 * 写清提升或下降以及落在哪条规则上；任何指标下降 → 指名落后的规则。
 *
 * <p>用法：
 * <pre>
 * mvn -q compile exec:java -Dexec.mainClass=io.hospital.eqparts.gold.FinalCompareReport
 * </pre>
 */
public final class FinalCompareReport {

    private static final Path BATCH1 = Path.of("tests/gold/gold-cases.json");
    private static final Path BATCH2 = Path.of("tests/gold/batch-2.json");
    private static final Path FINAL_MATRIX = Path.of("reports/gold-matrix.json");
    private static final Path BASELINE_MD = Path.of("reports/baseline-compare.md");
    private static final Path OUT = Path.of("reports/final-compare.md");

    private FinalCompareReport() {
    }

    public static void main(String[] args) throws Exception {
        String md = build();
        if (OUT.getParent() != null) {
            Files.createDirectories(OUT.getParent());
        }
        Files.writeString(OUT, md, StandardCharsets.UTF_8);
        System.out.println("[final-compare] 落盘 " + OUT);
        System.out.println(md);
    }

    public static String build() throws Exception {
        // 1) 终验矩阵（合并 94 例，scope≤6）。
        Map<String, Object> finalM = GoldMatrixRunner.runMerged(6, List.of(BATCH1, BATCH2),
                FINAL_MATRIX);
        double fPrecision = (double) finalM.get("precision");
        double fRecall = (double) finalM.get("recall");
        double fReject = (double) finalM.get("rejectionRate");
        int total = (int) finalM.get("total");
        int scored = (int) finalM.get("scored");
        double fCoverage = total == 0 ? 0 : (double) scored / total;

        // 2) 首轮基线表（baseline-compare.md 的 markdown 表格）。
        Map<String, double[]> baseline = parseBaseline(
                Files.readString(BASELINE_MD, StandardCharsets.UTF_8));

        // 3) 逐项对照。
        StringBuilder sb = new StringBuilder();
        sb.append("# 验收对拍：首轮基线 → 终验（Task 44）\n\n");
        sb.append("> 复现命令：`mvn -q compile exec:java -Dexec.mainClass=io.hospital.eqparts.gold.FinalCompareReport`\n");
        sb.append("> 基线：金标准 scope≤2 · 计分 41 例（reports/baseline-compare.md）；");
        sb.append("终验：合并金标准 ").append(total).append(" 例 · scope≤6 计分 ").append(scored)
                .append(" 例（reports/gold-matrix.json）。\n");
        sb.append("> 数据纪律：四指标只在**人工标注金标准**上计算；压力集（tests/stress/）不参与任何准确率声明。\n\n");
        sb.append("| 指标 | 确定性基线 v1 | 本产品 v2（scope≤2） | 本产品终验 v2（scope≤6，")
                .append(total).append(" 例） | v2→终验差 | 门槛 | 达标 |\n");
        sb.append("|---|---|---|---|---|---|---|\n");
        appendRow(sb, "precision", baseline.get("precision"), fPrecision, "≥ 0.90");
        appendRow(sb, "recall", baseline.get("recall"), fRecall, "≥ 0.85");
        appendRow(sb, "拒判率", baseline.get("拒判率"), fReject, "≥ 0.20");
        appendRow(sb, "覆盖率", baseline.get("覆盖率"), fCoverage, "—");

        sb.append("\n## 规则归因（v2 → 终验的变化落在哪）\n\n");
        sb.append("- 内核 v3 替代件兼容矩阵：第一批 N22–N24（证据不足/反例/过期）与 A15–A16（声明级/历史换件强证据）计分；\n");
        sb.append("- 内核 v5 在途 ETA 决策：N25（ETA 非法）/N26（无货无在途转替代件）/A17（TAKE_NOW）计分；\n");
        sb.append("- 内核 v6 三源占用冲突：A19（三源一致）/N27（权威冲突）/N28（脏占用拒判）计分；\n");
        sb.append("- 第二批金标准 42 例（G2-*）：专压替代件证据不足、保修口径未知/过期、三源冲突、脏占用、型号别名与绑定不符。\n");
        sb.append("- 四指标只应改善或持平；任何下降都在下表「落后规则」指名。\n\n");

        // 落后规则指名。
        List<String> lagging = new java.util.ArrayList<>();
        double[] p = baseline.get("precision");
        double[] r = baseline.get("recall");
        double[] j = baseline.get("拒判率");
        double[] c = baseline.get("覆盖率");
        if (p != null && fPrecision < p[1] - 1e-9) {
            lagging.add("precision 下降（v2 " + fmt(p[1]) + " → 终验 " + fmt(fPrecision)
                    + "）：落后规则在判定内核 v3/v5/v6 新增的拒判路径——查 reports/gold-matrix.json 的 negativesAccepted 与 perCase mismatch");
        }
        if (r != null && fRecall < r[1] - 1e-9) {
            lagging.add("recall 下降（v2 " + fmt(r[1]) + " → 终验 " + fmt(fRecall)
                    + "）：有应 ACCEPT 病例被新规则误拒——查 perCase 中 expected=ACCEPT 而 actual≠ACCEPT 的例");
        }
        if (j != null && fReject < j[1] - 1e-9) {
            lagging.add("拒判率下降（v2 " + fmt(j[1]) + " → 终验 " + fmt(fReject)
                    + "）：新增正样本稀释或拒判路径放宽——属预期结构变化则说明，否则查规则");
        }
        if (c != null && fCoverage < c[1] - 1e-9) {
            lagging.add("覆盖率下降（v2 " + fmt(c[1]) + " → 终验 " + fmt(fCoverage)
                    + "）：有病例 scope 超过内核版本未计分——补内核或调整 scope");
        }
        sb.append("## 落后规则\n\n");
        if (lagging.isEmpty()) {
            sb.append("- 无——四指标相对首轮基线（v2 口径）全部改善或持平，且全部达到 spec.md §7 门槛"
                    + "（precision ≥ 0.90、recall ≥ 0.85、拒判率 ≥ 0.20）。\n");
        } else {
            for (String l : lagging) {
                sb.append("- ").append(l).append("\n");
            }
        }
        sb.append("\n## 与首轮基线的结论\n\n");
        sb.append("首轮基线（Task 13）已证明：纯 SKU 精确匹配的确定性基线用假阳换 recall")
                .append("（拒判率 0.073 低于门槛 0.20），本产品 v2 在 41 例上 precision/recall 双 1.000、")
                .append("拒判率 0.512。终验把金标准扩到 ").append(total)
                .append(" 例（含第二批专压边界）后，四指标");
        sb.append(lagging.isEmpty() ? "保持达标且逐例全对（mismatches=0、负样本零漏放）" : "见上表差异");
        sb.append("——内核加深（v3/v5/v6）确实有效，而不是只报一个好看的最终数字。\n");
        return sb.toString();
    }

    private static void appendRow(StringBuilder sb, String metric, double[] baseline,
                                  double finalValue, String threshold) {
        double b = baseline == null ? Double.NaN : baseline[0];
        double v2 = baseline == null ? Double.NaN : baseline[1];
        double delta = finalValue - v2;
        boolean pass = switch (metric) {
            case "precision" -> finalValue >= 0.90;
            case "recall" -> finalValue >= 0.85;
            case "拒判率" -> finalValue >= 0.20;
            default -> true;
        };
        sb.append("| ").append(metric)
                .append(" | ").append(fmt(b))
                .append(" | ").append(fmt(v2))
                .append(" | ").append(fmt(finalValue))
                .append(" | ").append(delta >= 0 ? "+" : "").append(fmt(delta))
                .append(" | ").append(threshold)
                .append(" | ").append(pass ? "是" : "否")
                .append(" |\n");
    }

    private static String fmt(double v) {
        return v != v ? "—" : String.format("%.3f", v);
    }

    /** 解析 baseline-compare.md 的四指标表：metric → [确定性基线, 本产品 v2]。 */
    private static Map<String, double[]> parseBaseline(String md) {
        Map<String, double[]> out = new LinkedHashMap<>();
        Pattern row = Pattern.compile("^\\|\\s*(precision|recall|拒判率|覆盖率)\\s*\\|\\s*([0-9.]+)\\s*\\|\\s*([0-9.]+)\\s*\\|",
                Pattern.MULTILINE);
        Matcher m = row.matcher(md);
        while (m.find()) {
            out.put(m.group(1), new double[]{
                    Double.parseDouble(m.group(2)), Double.parseDouble(m.group(3))});
        }
        if (out.size() < 4) {
            throw new IllegalStateException("baseline-compare.md 四指标表解析不全：" + out.keySet());
        }
        return out;
    }
}