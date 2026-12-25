package io.hospital.eqparts.gold;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.hospital.eqparts.binding.BindingEngine;
import io.hospital.eqparts.domain.Conclusion;
import io.hospital.eqparts.domain.DemandRequest;
import io.hospital.eqparts.domain.PartsSnapshot;
import io.hospital.eqparts.domain.SourceRef;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 金标准混淆矩阵运行器（判定内核 v1，Task 5）。
 *
 * <p>把 {@code tests/gold/} 的每一个人工标注用例喂给 {@link BindingEngine}，
 * 在产品结论与期望结论之间算混淆矩阵，落盘 {@code reports/gold-matrix.json}：
 * precision / recall / 拒判率 三个数字 + 逐例明细。
 *
 * <p>口径（与 tests/gold/README.md 一致）：
 * <ul>
 *   <li>正类 = ACCEPT。precision = 期望ACCEPT且实际ACCEPT / 实际ACCEPT 总数；
 *       recall = 期望ACCEPT且实际ACCEPT / 期望ACCEPT 总数；</li>
 *   <li>拒判率 = 实际非 ACCEPT（REJECT + UNRESOLVED）/ 计分用例总数 ——
 *       拒判率过低说明在乱猜（spec.md §7）；</li>
 *   <li>{@code scope} 大于当前内核版本的用例照常运行并记录实际结论，
 *       但**不计入**头条指标（单列 notApplicable），避免拿还没实现的规则压低数字。</li>
 * </ul>
 *
 * <p>输出是金标准与引擎的纯函数：不落时间戳，同一命令重跑得到同一张表
 * （Task 13 基线对照的可复现要求）。
 *
 * <p>用法：
 * <pre>
 * mvn -q compile exec:java -Dexec.mainClass=io.hospital.eqparts.gold.GoldMatrixRunner \
 *     -Dexec.args="--scope 1 --out reports/gold-matrix.json"
 * </pre>
 */
public final class GoldMatrixRunner {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    /** 门槛（spec.md §7）：precision ≥ 0.90、recall ≥ 0.85、拒判率 ≥ 0.20。 */
    public static final double PRECISION_FLOOR = 0.90;
    public static final double RECALL_FLOOR = 0.85;
    public static final double REJECT_RATE_FLOOR = 0.20;

    private GoldMatrixRunner() {
    }

    public static void main(String[] args) throws Exception {
        int scope = 1;
        Path gold = Path.of("tests/gold/gold-cases.json");
        Path out = Path.of("reports/gold-matrix.json");
        for (int i = 0; i < args.length; i++) {
            switch (args[i]) {
                case "--scope" -> scope = Integer.parseInt(args[++i]);
                case "--gold" -> gold = Path.of(args[++i]);
                case "--out" -> out = Path.of(args[++i]);
                default -> {
                    System.err.println("未知参数：" + args[i]);
                    System.exit(2);
                }
            }
        }
        Map<String, Object> report = run(scope, gold, out);
        System.out.println("[gold-matrix] scope<=" + scope + " 计分 " + report.get("scored") + " 例 / 共 "
                + report.get("total") + " 例");
        System.out.println("  precision   = " + report.get("precision"));
        System.out.println("  recall      = " + report.get("recall"));
        System.out.println("  拒判率      = " + report.get("rejectionRate"));
        System.out.println("  达标        = " + report.get("pass"));
        System.out.println("  落盘        = " + out);
    }

    /** 跑一遍矩阵并落盘；返回报告内容（供测试断言）。 */
    public static Map<String, Object> run(int kernelScope, Path goldFile, Path outFile) throws Exception {
        return runMerged(kernelScope, List.of(goldFile), outFile);
    }

    /**
     * 合并矩阵（Task 44：第一批 + 第二批 ≥90 例一次跑全）。
     * 计分口径与单文件一致：scope ≤ kernelScope 的用例计入混淆矩阵，
     * 更高的单列「未达适用版本」。
     */
    @SuppressWarnings("unchecked")
    public static Map<String, Object> runMerged(int kernelScope, List<Path> goldFiles,
                                                Path outFile) throws Exception {
        List<Map.Entry<Path, JsonNode>> allCases = new ArrayList<>();
        for (Path f : goldFiles) {
            JsonNode doc = MAPPER.readTree(Files.readString(f, StandardCharsets.UTF_8));
            for (JsonNode c : doc.get("cases")) {
                allCases.add(Map.entry(f, c));
            }
        }

        List<Map<String, Object>> perCase = new ArrayList<>();
        List<Map<String, Object>> negativesAccepted = new ArrayList<>();
        List<Map<String, Object>> notApplicable = new ArrayList<>();

        int scored = 0;
        int expectedAccept = 0;
        int actualAccept = 0;
        int trueAccept = 0;
        int actualRejected = 0;
        int mismatches = 0;

        for (Map.Entry<Path, JsonNode> entry : allCases) {
            Path goldFile = entry.getKey();
            JsonNode c = entry.getValue();
            String caseId = c.get("case_id").asText();
            int scope = c.get("scope").asInt();
            String expected = c.get("expected_verdict").asText();
            boolean isNegative = c.get("is_negative").asBoolean();

            DemandRequest request = MAPPER.treeToValue(c.get("input").get("request"), DemandRequest.class);
            List<PartsSnapshot> inventory = readInventory(goldFile, c.get("input").get("inventory"));
            io.hospital.eqparts.binding.AlternativeMatrix matrix =
                    readAlternatives(c.get("input").get("alternatives"));
            Map<String, List<io.hospital.eqparts.binding.StockConflictChecker.StockReading>> stockSources =
                    readStockSources(c.get("input").get("sources"),
                            request.items().get(0).sku());

            List<Conclusion> conclusions =
                    new io.hospital.eqparts.binding.BindingEngine(goldFile.toString(), matrix, stockSources)
                            .evaluate(request, inventory);
            if (conclusions.size() != request.items().size()) {
                throw new IllegalStateException(caseId + " 结论条数与需求条数不一致");
            }
            Conclusion product = conclusions.get(0);
            String actual = product.verdict().name();

            Map<String, Object> row = new LinkedHashMap<>();
            row.put("case_id", caseId);
            row.put("scope", scope);
            row.put("expected_verdict", expected);
            row.put("actual_verdict", actual);
            row.put("expected_reason", c.has("expected_reason") && !c.get("expected_reason").isNull()
                    ? c.get("expected_reason").asText() : null);
            row.put("actual_reason", product.reason().name());
            row.put("evidenceCount", product.evidenceRefs().size());
            row.put("detail", product.detail());

            if (scope > kernelScope) {
                row.put("status", "notApplicable");
                notApplicable.add(row);
                perCase.add(row);
                continue;
            }

            boolean match = expected.equals(actual);
            row.put("status", match ? "match" : "mismatch");
            scored++;
            perCase.add(row);
            if (!match) {
                mismatches++;
            }
            if ("ACCEPT".equals(expected)) {
                expectedAccept++;
            }
            if ("ACCEPT".equals(actual)) {
                actualAccept++;
                if (match) {
                    trueAccept++;
                }
            }
            if (!"ACCEPT".equals(actual)) {
                actualRejected++;
            }
            // proof 要求：负样本中被判 ACCEPT 的条数有明细可查。
            if (isNegative && "ACCEPT".equals(actual)) {
                Map<String, Object> leak = new LinkedHashMap<>(row);
                leak.put("expected_basis", c.get("expected_basis").asText());
                negativesAccepted.add(leak);
            }
        }

        double precision = actualAccept == 0 ? 0.0 : (double) trueAccept / actualAccept;
        double recall = expectedAccept == 0 ? 0.0 : (double) trueAccept / expectedAccept;
        double rejectionRate = scored == 0 ? 0.0 : (double) actualRejected / scored;
        boolean pass = mismatches == 0
                && precision >= PRECISION_FLOOR
                && recall >= RECALL_FLOOR
                && rejectionRate >= REJECT_RATE_FLOOR;

        Map<String, Object> report = new LinkedHashMap<>();
        report.put("goldFile", goldFiles.stream()
                .map(p -> p.toString().replace('\\', '/')).toList());
        report.put("kernelScope", kernelScope);
        report.put("total", allCases.size());
        report.put("scored", scored);
        report.put("notApplicable", notApplicable.size());
        report.put("mismatches", mismatches);
        report.put("confusion", Map.of(
                "expectedAccept", expectedAccept,
                "actualAccept", actualAccept,
                "trueAccept", trueAccept,
                "actualRejectedOrUnresolved", actualRejected));
        report.put("precision", round(precision));
        report.put("recall", round(recall));
        report.put("rejectionRate", round(rejectionRate));
        report.put("thresholds", Map.of(
                "precision", ">= " + PRECISION_FLOOR,
                "recall", ">= " + RECALL_FLOOR,
                "rejectionRate", ">= " + REJECT_RATE_FLOOR));
        report.put("pass", pass);
        report.put("negativesAccepted", negativesAccepted);
        report.put("perCase", perCase);

        if (outFile != null) {
            Path parent = outFile.getParent();
            if (parent != null) {
                Files.createDirectories(parent);
            }
            Files.writeString(outFile,
                    MAPPER.writerWithDefaultPrettyPrinter().writeValueAsString(report),
                    StandardCharsets.UTF_8);
        }
        return report;
    }

    /** 金标准三源占用读数 → sku 键控的读数表（无 sources 字段返回空表）。 */
    public static Map<String, List<io.hospital.eqparts.binding.StockConflictChecker.StockReading>>
            readStockSources(JsonNode node, String sku) {
        Map<String, List<io.hospital.eqparts.binding.StockConflictChecker.StockReading>> map =
                new LinkedHashMap<>();
        if (node == null || node.isNull()) {
            return map;
        }
        List<io.hospital.eqparts.binding.StockConflictChecker.StockReading> readings =
                new ArrayList<>();
        for (String source : new String[]{"api", "dbView", "file"}) {
            JsonNode r = node.get(source);
            if (r == null || r.isNull()) {
                continue;
            }
            readings.add(new io.hospital.eqparts.binding.StockConflictChecker.StockReading(
                    source,
                    r.hasNonNull("onHand") && !r.get("onHand").isNull()
                            ? r.get("onHand").asInt() : null,
                    r.hasNonNull("reserved") && !r.get("reserved").isNull()
                            ? r.get("reserved").asInt() : null,
                    r.hasNonNull("retrievedAt") ? r.get("retrievedAt").asText() : "",
                    r.hasNonNull("loc") ? r.get("loc").asText() : source));
        }
        map.put(sku, readings);
        return map;
    }

    /** 金标准替代件证据 → AlternativeMatrix（按 sku+forSku 分组合并证据条目）。 */
    public static io.hospital.eqparts.binding.AlternativeMatrix readAlternatives(JsonNode node) {
        io.hospital.eqparts.binding.AlternativeMatrix matrix =
                new io.hospital.eqparts.binding.AlternativeMatrix();
        if (node == null || !node.isArray()) {
            return matrix;
        }
        Map<String, io.hospital.eqparts.binding.AlternativeMatrix.Candidate> grouped =
                new LinkedHashMap<>();
        for (JsonNode a : node) {
            String sku = a.get("sku").asText();
            String forSku = a.hasNonNull("forSku") ? a.get("forSku").asText() : null;
            String key = sku + "|" + forSku;
            io.hospital.eqparts.binding.AlternativeMatrix.EvidenceType type =
                    io.hospital.eqparts.binding.AlternativeMatrix.EvidenceType
                            .valueOf(a.get("evidenceType").asText());
            java.time.LocalDate recordDate = null;
            if (a.hasNonNull("recordDate") && !a.get("recordDate").asText().isBlank()) {
                try {
                    recordDate = java.time.LocalDate.parse(a.get("recordDate").asText());
                } catch (Exception ignored) {
                    // 日期非法 → 当无日期证据处理（判定算子按未过期以外的最弱证据走）
                }
            }
            io.hospital.eqparts.binding.AlternativeMatrix.Evidence evidence =
                    new io.hospital.eqparts.binding.AlternativeMatrix.Evidence(
                            type,
                            a.hasNonNull("sourceRef") ? a.get("sourceRef").asText() : null,
                            recordDate,
                            a.hasNonNull("counterExample") && a.get("counterExample").asBoolean(),
                            a.hasNonNull("counterRef") ? a.get("counterRef").asText() : null);
            grouped.computeIfAbsent(key, k -> new io.hospital.eqparts.binding.AlternativeMatrix.Candidate(
                    sku, forSku, new ArrayList<>()));
            grouped.get(key).evidences().add(evidence);
        }
        // Candidate 的 evidences 是不可变 List.of() 默认——重建为可变副本再入矩阵。
        for (io.hospital.eqparts.binding.AlternativeMatrix.Candidate c : grouped.values()) {
            matrix.add(new io.hospital.eqparts.binding.AlternativeMatrix.Candidate(
                    c.sku(), c.forSku(), List.copyOf(c.evidences())));
        }
        return matrix;
    }

    /** 金标准库存行 → PartsSnapshot；sourceRef 由运行器合成（指向金标准文件与行序）。 */
    private static List<PartsSnapshot> readInventory(Path goldFile, JsonNode inventory) throws Exception {
        List<PartsSnapshot> rows = new ArrayList<>();
        int i = 0;
        for (JsonNode node : inventory) {
            PartsSnapshot base = MAPPER.treeToValue(node, PartsSnapshot.class);
            SourceRef ref = SourceRef.fileCell(
                    goldFile.toString().replace('\\', '/'), "gold", i + 1, "备件料号", base.sku());
            rows.add(new PartsSnapshot(
                    base.woNo(), base.assetNo(), base.model(), base.suffix(), base.serialNo(),
                    base.sku(), base.onHand(), base.reserved(), base.inTransitEta(), base.location(),
                    base.warrantyFrom(), base.warrantyTo(), base.vendor(), base.contractNo(), ref));
            i++;
        }
        return rows;
    }

    private static double round(double v) {
        return Math.round(v * 10000.0) / 10000.0;
    }
}