package io.hospital.eqparts;

import io.hospital.eqparts.gold.BaselineCompare;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 基线对照验收（Task 13）：reports/baseline-compare.md 落盘、四行指标齐备、
 * 同命令重跑结果一致（无时间戳纯函数）。
 */
class BaselineCompareTest {

    @Test
    @DisplayName("基线对照：四指标落盘且重跑一致")
    void baselineCompareIsReproducible() throws Exception {
        Path gold = Path.of("tests/gold/gold-cases.json");
        String first = BaselineCompare.compare(gold, 2);
        String second = BaselineCompare.compare(gold, 2);
        assertEquals(first, second, "同命令重跑必须得到同一张表");

        Path out = Path.of("reports/baseline-compare.md");
        Files.createDirectories(out.getParent());
        Files.writeString(out, first, StandardCharsets.UTF_8);
        String onDisk = Files.readString(out, StandardCharsets.UTF_8);

        assertAll(
                () -> assertTrue(onDisk.contains("| precision |"), "缺 precision 行"),
                () -> assertTrue(onDisk.contains("| recall |"), "缺 recall 行"),
                () -> assertTrue(onDisk.contains("| 拒判率 |"), "缺拒判率行"),
                () -> assertTrue(onDisk.contains("| 覆盖率 |"), "缺覆盖率行"),
                () -> assertTrue(onDisk.contains("人工标注金标准"), "必须声明数据纪律"),
                () -> assertTrue(onDisk.contains("不参与任何准确率声明"), "压力集隔离声明"));
        System.out.println("[baseline-compare] 已落盘 " + out.toAbsolutePath());
    }
}