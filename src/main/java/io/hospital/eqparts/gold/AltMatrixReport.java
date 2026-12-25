package io.hospital.eqparts.gold;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.hospital.eqparts.binding.AlternativeMatrix;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 替代件兼容矩阵报告（Task 17）：把金标准 scope=3 用例与三条边界用例
 * （同后缀两替代件 / 证据互相矛盾 / 证据超出有效年限）跑成
 * {@code reports/alt-matrix.json}：每个候选替代件的证据条目与强度等级、
 * 判定结果、evidenceRefs 数量、处置建议。
 *
 * <p>输出是纯函数（无时间戳），同一命令重跑得到同一份报告。
 * 用法：
 * <pre>
 * mvn -q compile exec:java -Dexec.mainClass=io.hospital.eqparts.gold.AltMatrixReport
 * </pre>
 */
public final class AltMatrixReport {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private AltMatrixReport() {
    }

    public static void main(String[] args) throws Exception {
        Path gold = Path.of("tests/gold/gold-cases.json");
        Path out = Path.of("reports/alt-matrix.json");
        Map<String, Object> report = build(gold);
        if (out.getParent() != null) {
            Files.createDirectories(out.getParent());
        }
        Files.writeString(out,
                MAPPER.writerWithDefaultPrettyPrinter().writeValueAsString(report),
                StandardCharsets.UTF_8);
        System.out.println("[alt-matrix] 落盘 " + out + " · 摘要 " + report.get("summary"));
    }

    @SuppressWarnings("unchecked")
    public static Map<String, Object> build(Path goldFile) throws Exception {
        JsonNode doc = MAPPER.readTree(Files.readString(goldFile, StandardCharsets.UTF_8));
        List<Map<String, Object>> entries = new ArrayList<>();
        Map<String, Integer> tally = new LinkedHashMap<>();
        boolean compatibleAllCarryRefs = true;
        boolean catalogNoteAllUnverified = true;

        // 1) 金标准 scope=3 用例。
        for (JsonNode c : doc.get("cases")) {
            if (c.get("scope").asInt() != 3) {
                continue;
            }
            AlternativeMatrix matrix = GoldMatrixRunner.readAlternatives(c.get("input").get("alternatives"));
            String forSku = c.get("input").get("request").get("items").get(0).get("sku").asText();
            String faultDate = c.get("input").get("request").get("faultDate").asText();
            LocalDate asOf = faultDate == null || faultDate.isBlank()
                    ? LocalDate.of(2026, 11, 1) : LocalDate.parse(faultDate);
            Map<String, Object> entry = new LinkedHashMap<>();
            entry.put("case_id", c.get("case_id").asText());
            entry.put("source", "gold-scope3");
            entry.put("forSku", forSku);
            entry.put("expected_verdict", c.get("expected_verdict").asText());
            List<Map<String, Object>> candidateRows = new ArrayList<>();
            for (AlternativeMatrix.Candidate candidate : matrix.all()) {
                AlternativeMatrix.Judgment j = matrix.judge(candidate, asOf);
                candidateRows.add(candidateRow(candidate, j));
                tally.merge(j.compatibility().name(), 1, Integer::sum);
                if (j.compatibility() == AlternativeMatrix.Compatibility.COMPATIBLE
                        && j.evidenceRefs().isEmpty()) {
                    compatibleAllCarryRefs = false;
                }
                boolean noteOnly = candidate.evidences().stream()
                        .allMatch(e -> e.type() == AlternativeMatrix.EvidenceType.CATALOG_NOTE);
                if (noteOnly && j.compatibility() == AlternativeMatrix.Compatibility.COMPATIBLE) {
                    catalogNoteAllUnverified = false;
                }
            }
            entry.put("candidates", candidateRows);
            entries.add(entry);
        }

        // 2) 三条边界用例。
        for (Map<String, Object> boundary : boundaryCases()) {
            AlternativeMatrix matrix = (AlternativeMatrix) boundary.get("matrix");
            String forSku = (String) boundary.get("forSku");
            Map<String, Object> entry = new LinkedHashMap<>();
            entry.put("case_id", boundary.get("case_id"));
            entry.put("source", "boundary");
            entry.put("note", boundary.get("note"));
            entry.put("forSku", forSku);
            List<Map<String, Object>> candidateRows = new ArrayList<>();
            for (AlternativeMatrix.Candidate candidate : matrix.all()) {
                AlternativeMatrix.Judgment j = matrix.judge(candidate, LocalDate.of(2026, 11, 1));
                candidateRows.add(candidateRow(candidate, j));
                tally.merge(j.compatibility().name(), 1, Integer::sum);
                if (j.compatibility() == AlternativeMatrix.Compatibility.COMPATIBLE
                        && j.evidenceRefs().isEmpty()) {
                    compatibleAllCarryRefs = false;
                }
            }
            entry.put("candidates", candidateRows);
            entries.add(entry);
        }

        Map<String, Object> report = new LinkedHashMap<>();
        report.put("spec", "alt-matrix/v1");
        report.put("note", "替代件兼容矩阵：没有证据就不判兼容。证据强度：声明级·强 / 历史换件级·中 / 备注级·弱；"
                + "有效年限 " + AlternativeMatrix.EVIDENCE_VALID_YEARS + " 年；"
                + "兼容结论一律标「待人工选型」，不自动写回（spec.md §13）。");
        report.put("entries", entries);
        report.put("summary", Map.of(
                "judgments", tally,
                "compatibleAllCarryRefs", compatibleAllCarryRefs,
                "catalogNoteAllUnverified", catalogNoteAllUnverified));
        return report;
    }

    private static Map<String, Object> candidateRow(
            AlternativeMatrix.Candidate candidate, AlternativeMatrix.Judgment j) {
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("sku", candidate.sku());
        row.put("evidences", candidate.evidences().stream().map(e -> {
            Map<String, Object> ev = new LinkedHashMap<>();
            ev.put("type", e.type().name());
            ev.put("typeZh", e.type().zh());
            ev.put("strength", e.strength());
            ev.put("locator", e.locator());
            ev.put("recordDate", e.recordDate() == null ? null : e.recordDate().toString());
            ev.put("counterExample", e.counterExample());
            if (e.counterExample() && e.counterRef() != null) {
                ev.put("counterRef", e.counterRef());
            }
            return ev;
        }).toList());
        row.put("compatibility", j.compatibility().name());
        row.put("compatibilityZh", j.compatibility().zh());
        row.put("evidenceRefs", j.evidenceRefs().size());
        row.put("detail", j.detail());
        row.put("handlingHint", j.handlingHint());
        row.put("expired", j.expired());
        return row;
    }

    /** 三条边界用例：同后缀两替代件 / 证据互相矛盾 / 证据超出有效年限。 */
    private static List<Map<String, Object>> boundaryCases() {
        List<Map<String, Object>> cases = new ArrayList<>();

        // 边界 1：同后缀两个替代件 —— 各自独立判定，不互相冒充。
        AlternativeMatrix m1 = new AlternativeMatrix();
        m1.add(new AlternativeMatrix.Candidate("0088005-GB", "0088005", List.of(
                new AlternativeMatrix.Evidence(AlternativeMatrix.EvidenceType.MANIFEST_DECLARATION,
                        "备件目录·厂商兼容声明页", LocalDate.of(2026, 1, 10), false, null))));
        m1.add(new AlternativeMatrix.Candidate("0088005-B", "0088005", List.of(
                new AlternativeMatrix.Evidence(AlternativeMatrix.EvidenceType.HISTORICAL_SWAP,
                        "WO-EXAMPLE-051 结案记录", LocalDate.of(2025, 6, 1), false, null))));
        cases.add(boundary("BOUNDARY-SAME-SUFFIX", m1, "0088005",
                "同后缀两个替代件：声明级判兼容，单次历史换件判证据不足，互不牵连"));

        // 边界 2：证据互相矛盾 —— 声明兼容但有装不上/返修反例 → 反例优先。
        AlternativeMatrix m2 = new AlternativeMatrix();
        m2.add(new AlternativeMatrix.Candidate("0088005-GB", "0088005", List.of(
                new AlternativeMatrix.Evidence(AlternativeMatrix.EvidenceType.MANIFEST_DECLARATION,
                        "备件目录·厂商兼容声明页", LocalDate.of(2026, 1, 10), false, null),
                new AlternativeMatrix.Evidence(AlternativeMatrix.EvidenceType.HISTORICAL_SWAP,
                        "WO-EXAMPLE-051 结案记录", LocalDate.of(2024, 3, 15), true,
                        "WO-EXAMPLE-077 返修记录·装不上退回"))));
        cases.add(boundary("BOUNDARY-CONFLICT", m2, "0088005",
                "证据互相矛盾：厂商声明 vs 返修反例 → 反例优先降级 INCOMPATIBLE 并附反例定位"));

        // 边界 3：证据超出有效年限 —— 两次换件但都在 5 年前 → 历史参考 · 需核实。
        AlternativeMatrix m3 = new AlternativeMatrix();
        m3.add(new AlternativeMatrix.Candidate("0088005-GB", "0088005", List.of(
                new AlternativeMatrix.Evidence(AlternativeMatrix.EvidenceType.HISTORICAL_SWAP,
                        "WO-EXAMPLE-019 结案记录", LocalDate.of(2019, 1, 5), false, null),
                new AlternativeMatrix.Evidence(AlternativeMatrix.EvidenceType.HISTORICAL_SWAP,
                        "WO-EXAMPLE-023 结案记录", LocalDate.of(2019, 8, 20), false, null))));
        cases.add(boundary("BOUNDARY-EXPIRED", m3, "0088005",
                "证据超出有效年限（2019 年，> 5 年）：不判兼容，标「历史参考 · 需核实」"));
        return cases;
    }

    private static Map<String, Object> boundary(String caseId, AlternativeMatrix matrix,
                                                String forSku, String note) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("case_id", caseId);
        m.put("matrix", matrix);
        m.put("forSku", forSku);
        m.put("note", note);
        return m;
    }
}