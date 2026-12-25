package io.hospital.eqparts;

import io.hospital.eqparts.binding.StockConflictChecker;
import io.hospital.eqparts.gold.StockConflictReport;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 三源占用交叉核对验收（Task 19，binding v5）：比对算子 + 消解纪律 +
 * 脏占用拒判 + 冲突件不进可递交清单 + reports/stock-conflict.md 落盘可重跑。
 */
class StockConflictTest {

    private static StockConflictChecker.StockReading r(String source, Integer onHand, Integer reserved) {
        return new StockConflictChecker.StockReading(source, onHand, reserved,
                "2026-11-01 08:0" + source.length(), source + " 定位");
    }

    @Test
    @DisplayName("三源一致：无差异行，权威读数 = 接口")
    void consistentThreeSources() {
        StockConflictChecker.ConflictReport report = StockConflictChecker.compare(
                "0088005", "W1", List.of(r("file", 2, 1), r("api", 2, 1), r("dbView", 2, 1)));
        assertAll(
                () -> assertTrue(report.consistent()),
                () -> assertFalse(report.dirty()),
                () -> assertTrue(report.diffs().isEmpty(), "一致时无差异行"),
                () -> assertEquals("api", report.authoritative().source(), "接口优先为权威"));
    }

    @Test
    @DisplayName("接口与库视图冲突：不一致 + 差异明细带两源数字与定位")
    void apiVsDbViewConflict() {
        StockConflictChecker.ConflictReport report = StockConflictChecker.compare(
                "0088005", "W1", List.of(r("file", 2, 1), r("api", 2, 1), r("dbView", 2, 0)));
        assertAll(
                () -> assertFalse(report.consistent()),
                () -> assertEquals(1, report.diffs().size()),
                () -> assertTrue(report.diffs().get(0).contains("占用量不一致"), report.diffs().get(0)),
                () -> assertTrue(report.diffs().get(0).contains("接口"), report.diffs().get(0)),
                () -> assertTrue(report.diffs().get(0).contains("库视图"), report.diffs().get(0)),
                () -> assertTrue(report.diffs().get(0).contains("差 1"), "差异多少要落明细：" + report.diffs().get(0)));
    }

    @Test
    @DisplayName("三源全不同：在库与占用都落差异明细")
    void allThreeDiffer() {
        StockConflictChecker.ConflictReport report = StockConflictChecker.compare(
                "0088005", "W1", List.of(r("file", 4, 2), r("api", 2, 1), r("dbView", 3, 0)));
        assertAll(
                () -> assertFalse(report.consistent()),
                () -> assertTrue(report.diffs().stream().anyMatch(d -> d.contains("在库量不一致"))),
                () -> assertTrue(report.diffs().stream().anyMatch(d -> d.contains("占用量不一致"))),
                () -> assertTrue(report.diffs().stream().anyMatch(d -> d.contains("文件投递与权威源不一致")),
                        "补充源差异也要落明细"));
    }

    @Test
    @DisplayName("脏占用：reserved 为负 / 大于 onHand / onHand 为负都判脏")
    void dirtyReadings() {
        assertTrue(r("api", 2, 3).dirty(), "占用大于在库 → 脏");
        assertTrue(r("api", 2, -1).dirty(), "占用为负 → 脏");
        assertTrue(r("api", -1, 0).dirty(), "在库为负 → 脏");
        assertFalse(r("api", 2, 1).dirty());
        assertFalse(r("api", null, null).dirty(), "缺失走判定内核缺字段拒判，不重复判脏");

        StockConflictChecker.ConflictReport report = StockConflictChecker.compare(
                "0088005", "W1", List.of(r("file", 2, 3), r("api", 2, 3), r("dbView", 2, 3)));
        assertAll(
                () -> assertTrue(report.dirty()),
                () -> assertEquals("api", report.dirtySource()),
                () -> assertTrue(report.diffs().get(0).contains("占用量 3 大于在库量 2"),
                        report.diffs().get(0)));
    }

    @Test
    @DisplayName("reports/stock-conflict.md：四用例落盘、重跑一致、冲突件不进可递交清单")
    void reportIsWrittenAndDisciplined() throws Exception {
        String first = StockConflictReport.build();
        String second = StockConflictReport.build();
        assertEquals(first, second, "重跑必须得到同一份报告");

        Path out = Path.of("reports/stock-conflict.md");
        Files.createDirectories(out.getParent());
        Files.writeString(out, first, StandardCharsets.UTF_8);
        assertTrue(Files.exists(out));

        assertAll(
                () -> assertTrue(first.contains("| 三源一致 |"), "缺三源一致用例"),
                () -> assertTrue(first.contains("| 接口与库视图冲突 |"), "缺接口库视图冲突用例"),
                () -> assertTrue(first.contains("| 三源全不同 |"), "缺三源全不同用例"),
                () -> assertTrue(first.contains("| 脏占用（占用大于在库） |"), "缺脏占用用例"),
                () -> assertTrue(first.contains("UNRESOLVED"), "冲突用例判 UNRESOLVED"),
                () -> assertTrue(first.contains("DIRTY_RESERVED"), "脏占用判 DIRTY_RESERVED"),
                () -> assertTrue(first.contains("不在可递交清单"), "冲突/脏占用件不进可递交清单"),
                () -> assertTrue(first.contains("库存占用异常，请库管核对"), "脏占用提示语"),
                () -> assertTrue(first.contains("无（三源一致）"), "三源一致时无差异行"));
        // 引擎集成：判定内核在冲突/脏占用时给出的拒判码。
        assertNotNull(ReasonCodesHold.STOCK_CONFLICT);
        assertNotNull(ReasonCodesHold.DIRTY_RESERVED);
    }

    /** 拒判码存在性（编译期即可保证，这里显式断言便于阅读）。 */
    private static final class ReasonCodesHold {
        static final io.hospital.eqparts.domain.ReasonCode STOCK_CONFLICT =
                io.hospital.eqparts.domain.ReasonCode.STOCK_CONFLICT;
        static final io.hospital.eqparts.domain.ReasonCode DIRTY_RESERVED =
                io.hospital.eqparts.domain.ReasonCode.DIRTY_RESERVED;
    }
}