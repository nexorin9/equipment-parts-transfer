package io.hospital.eqparts;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.hospital.eqparts.gold.GoldMatrixRunner;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 判定内核混淆矩阵验收（Task 5 起；Task 6 升 scope 2；Task 17 升 scope 3；
 * Task 19/20 升 scope 6 —— 替代件 / 三源冲突 / ETA 决策全部就位）。
 *
 * <p>门槛（spec.md §7）：precision ≥ 0.90、recall ≥ 0.85、拒判率 ≥ 0.20。
 * 计分范围 = scope ≤ 内核版本的用例；scope 更高的用例照常运行但不计入头条数字。
 * v1 = R1/R2/SKU/R5 基础绑定（32 例）；v2 加 R4 保修三档（+9 例）；
 * v3 加替代件兼容矩阵（+5 例）；v5/v6 加在途决策与三源冲突（+6 例）。
 */
class GoldMatrixTest {

    private static final Path REPORT = Path.of("reports/gold-matrix-batch1.json");
    private static final Path GOLD = Path.of("tests/gold/gold-cases.json");
    private static final ObjectMapper MAPPER = new ObjectMapper();

    @Test
    @DisplayName("金标准 v6（第一批 52 例回归）：scope≤6 全量计分三数达标、负样本零漏放、逐例全对、落盘可复现")
    void matrixMeetsThresholds() throws Exception {
        // v1 回归：scope≤1 的 32 例必须仍全对（内核加深不许把旧用例判坏）。
        Map<String, Object> v1 = GoldMatrixRunner.run(1, GOLD, null);
        assertEquals(0, v1.get("mismatches"), "v1 计分用例必须逐例全对");
        assertTrue((double) v1.get("precision") >= GoldMatrixRunner.PRECISION_FLOOR);
        assertTrue((double) v1.get("recall") >= GoldMatrixRunner.RECALL_FLOOR);
        assertTrue((double) v1.get("rejectionRate") >= GoldMatrixRunner.REJECT_RATE_FLOOR);

        // 当前内核（v6）：落盘报告。
        Map<String, Object> report = GoldMatrixRunner.run(6, GOLD, REPORT);

        int scored = (int) report.get("scored");
        int total = (int) report.get("total");
        double precision = (double) report.get("precision");
        double recall = (double) report.get("recall");
        double rejectionRate = (double) report.get("rejectionRate");
        System.out.println("[gold-matrix v6] 计分 " + scored + "/" + total
                + " precision=" + precision + " recall=" + recall + " 拒判率=" + rejectionRate);

        assertAll(
                () -> assertEquals(52, scored, "scope≤6 应计分全部 52 例"),
                () -> assertEquals(0, report.get("mismatches"), "v6 计分用例必须逐例全对"),
                () -> assertTrue(precision >= GoldMatrixRunner.PRECISION_FLOOR),
                () -> assertTrue(recall >= GoldMatrixRunner.RECALL_FLOOR),
                () -> assertTrue(rejectionRate >= GoldMatrixRunner.REJECT_RATE_FLOOR),
                () -> assertTrue((Boolean) report.get("pass"), "矩阵必须达标"),
                () -> assertTrue(((java.util.List<?>) report.get("negativesAccepted")).isEmpty(),
                        "负样本被判 ACCEPT 的明细必须为空（有漏放）"));

        // 落盘文件存在且与返回值一致；重跑得到同一张表（无时间戳，纯函数）。
        assertTrue(Files.exists(REPORT), "reports/gold-matrix-batch1.json 必须落盘");
        JsonNode onDisk = MAPPER.readTree(Files.readString(REPORT, StandardCharsets.UTF_8));
        assertEquals(scored, onDisk.get("scored").asInt());
        assertEquals(precision, onDisk.get("precision").asDouble(), 1e-9);

        Map<String, Object> again = GoldMatrixRunner.run(6, GOLD, null);
        assertEquals(report.get("perCase"), again.get("perCase"), "同命令重跑逐例明细必须一致");
        assertEquals(report.get("precision"), again.get("precision"));
        assertEquals(report.get("recall"), again.get("recall"));
        assertEquals(report.get("rejectionRate"), again.get("rejectionRate"));
    }

    @Test
    @DisplayName("每条产品结论都带出处（文件 + 行号），后缀缺失/序列号不一致一律拒判")
    void everyConclusionCarriesAnchorAndHardCasesReject() throws Exception {
        Map<String, Object> report = GoldMatrixRunner.run(1, GOLD, null);
        @SuppressWarnings("unchecked")
        java.util.List<Map<String, Object>> perCase =
                (java.util.List<Map<String, Object>>) report.get("perCase");

        for (Map<String, Object> row : perCase) {
            int evidence = (int) row.get("evidenceCount");
            assertTrue(evidence > 0, row.get("case_id") + " 结论必须带出处");
        }
        // 金标准里后缀缺失（N02）与序列号不一致（N06/N07）必须拒判。
        for (String id : new String[]{"GOLD-N02", "GOLD-N06", "GOLD-N07", "GOLD-N05"}) {
            Map<String, Object> row = perCase.stream()
                    .filter(r -> id.equals(r.get("case_id"))).findFirst().orElseThrow();
            assertEquals("REJECT", row.get("actual_verdict"), id + " 必须拒判");
        }
    }
}