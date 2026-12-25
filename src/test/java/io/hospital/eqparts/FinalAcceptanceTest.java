package io.hospital.eqparts;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.hospital.eqparts.gold.GoldMatrixRunner;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 验收对拍终验（Task 44）：扩充后的金标准（第一批 52 + 第二批 42 = 94 例）
 * 跑全部判定，落 reports/gold-matrix.json 四指标（precision / recall / 拒判率 /
 * 覆盖率），核对门槛 precision ≥ 0.90、recall ≥ 0.85、拒判率 ≥ 0.20，
 * 负样本零漏放、逐例全对、重跑一致。
 */
class FinalAcceptanceTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final Path BATCH1 = Path.of("tests/gold/gold-cases.json");
    private static final Path BATCH2 = Path.of("tests/gold/batch-2.json");
    private static final Path REPORT = Path.of("reports/gold-matrix.json");

    @Test
    @DisplayName("终验矩阵：94 例全量计分、四指标达标、负样本零漏放、落盘可复现")
    void finalMatrixMeetsThresholds() throws Exception {
        Map<String, Object> report = GoldMatrixRunner.runMerged(6, List.of(BATCH1, BATCH2), REPORT);

        int total = (int) report.get("total");
        int scored = (int) report.get("scored");
        double precision = (double) report.get("precision");
        double recall = (double) report.get("recall");
        double rejectionRate = (double) report.get("rejectionRate");
        double coverage = total == 0 ? 0 : (double) scored / total;
        System.out.println("[gold-final] 计分 " + scored + "/" + total
                + " precision=" + precision + " recall=" + recall
                + " 拒判率=" + rejectionRate + " 覆盖率=" + coverage);

        assertAll(
                () -> assertEquals(94, total, "合并金标准 ≥ 90 例（实际 94）"),
                () -> assertEquals(94, scored, "scope≤6 应全量计分"),
                () -> assertEquals(0, report.get("mismatches"), "94 例必须逐例全对"),
                () -> assertTrue(precision >= GoldMatrixRunner.PRECISION_FLOOR,
                        "precision ≥ 0.90，实际 " + precision),
                () -> assertTrue(recall >= GoldMatrixRunner.RECALL_FLOOR,
                        "recall ≥ 0.85，实际 " + recall),
                () -> assertTrue(rejectionRate >= GoldMatrixRunner.REJECT_RATE_FLOOR,
                        "拒判率 ≥ 0.20，实际 " + rejectionRate),
                () -> assertTrue((Boolean) report.get("pass"), "矩阵必须达标"),
                () -> assertTrue(((List<?>) report.get("negativesAccepted")).isEmpty(),
                        "负样本被判 ACCEPT 的明细必须为空（有漏放）"),
                () -> assertTrue(coverage >= 0.99, "覆盖率（计分/总数）"));

        // 落盘可复现：重跑（不落盘）perCase 与指标一致。
        Map<String, Object> again = GoldMatrixRunner.runMerged(6, List.of(BATCH1, BATCH2), null);
        assertAll(
                () -> assertEquals(report.get("perCase"), again.get("perCase"),
                        "同命令重跑逐例明细必须一致"),
                () -> assertEquals(precision, again.get("precision")),
                () -> assertEquals(recall, again.get("recall")),
                () -> assertEquals(rejectionRate, again.get("rejectionRate")));

        // gold-matrix.json 含四指标（proof 要求）。
        assertTrue(Files.exists(REPORT), "reports/gold-matrix.json 必须落盘");
        var onDisk = MAPPER.readTree(Files.readString(REPORT, StandardCharsets.UTF_8));
        assertAll(
                () -> assertTrue(onDisk.has("precision") && onDisk.has("recall")
                        && onDisk.has("rejectionRate"), "四指标字段齐全"),
                () -> assertEquals(94, onDisk.get("total").asInt()));
    }
}