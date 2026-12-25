package io.hospital.eqparts;

import io.hospital.eqparts.binding.BatchEvaluator;
import io.hospital.eqparts.binding.BatchEvaluator.BatchItem;
import io.hospital.eqparts.binding.BatchEvaluator.BatchLoadException;
import io.hospital.eqparts.binding.BatchEvaluator.BatchReport;
import io.hospital.eqparts.binding.BatchEvaluator.ItemSummary;
import io.hospital.eqparts.binding.TransitDecider;
import io.hospital.eqparts.domain.DemandRequest;
import io.hospital.eqparts.domain.PartsSnapshot;
import io.hospital.eqparts.domain.ReasonCode;
import io.hospital.eqparts.domain.SourceRef;
import io.hospital.eqparts.domain.Verdict;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 多机台批量评估验收（Task 21，binding v7）：三类边界用例（全成功 / 部分缺字段 /
 * 全部失败）+ 单件失败隔离 + 分类计数相加等于总数 + 批量/单件导出同结构 +
 * 证据逐件可点回。
 */
class BatchEvaluatorTest {

    private static BatchItem item(String id, String assetNo, String sku, int qty, String eta) {
        return new BatchItem(id, "WO-" + id, assetNo, "SN-" + id, "BS-200", "A",
                "2026-11-01", "W1", List.of(new DemandRequest.DemandItem(sku, qty)));
    }

    private static PartsSnapshot rowFor(BatchItem item, String sku, Integer onHand, Integer reserved,
                                        String eta) {
        return new PartsSnapshot(item.woNo(), item.assetNo(), item.model(), item.suffix(),
                item.serialNo(), sku, onHand, reserved, eta, "城东库·A区·1号架",
                "2026-01-01", "2026-12-31", "示例医疗", "HT-1",
                SourceRef.fileCell("batch-test.xlsx", "备件库存", 3, "备件料号", sku));
    }

    /** 正常 loader：按 assetNo 造一行库存。 */
    private static BatchEvaluator.BatchDataLoader healthyLoader() {
        return item -> List.of(rowFor(item, item.items().get(0).sku(), 2, 1, ""));
    }

    @Test
    @DisplayName("边界 1/3 全成功：三件三组，汇总「共 3 件：可现取 1 / 需等在途 1 / 需替代件 1 / 待人工 0」")
    void allSucceed() {
        List<BatchItem> batch = List.of(
                item("B1", "EQ-B1", "0088005", 1, ""),
                item("B2", "EQ-B2", "0088006", 2, "2026-11-06"),
                item("B3", "EQ-B3", "0088007", 1, ""));
        BatchEvaluator.BatchDataLoader loader = i -> {
            String sku = i.items().get(0).sku();
            String eta = sku.equals("0088006") ? "2026-11-06" : "";
            int onHand = sku.equals("0088007") ? 0 : 2;
            return List.of(rowFor(i, sku, onHand, onHand == 2 ? 1 : 0, eta));
        };

        BatchReport report = BatchEvaluator.evaluate(batch, loader);
        assertAll(
                () -> assertEquals(3, report.totalItems()),
                () -> assertEquals(1, report.takeNow()),
                () -> assertEquals(1, report.waitInTransit()),
                () -> assertEquals(1, report.needSubstitute()),
                () -> assertEquals(0, report.manualPending()),
                () -> assertEquals(3, report.takeNow() + report.waitInTransit()
                        + report.needSubstitute() + report.manualPending(),
                        "各分类计数相加等于总数"),
                () -> assertTrue(report.summaryLine().contains("共 3 件"), report.summaryLine()),
                () -> assertEquals(3, report.items().size(), "1 份汇总 + 3 份逐件明细"));
        // 逐件明细的决策与证据。
        ItemSummary b2 = report.items().get(1);
        assertAll(
                () -> assertEquals("WAIT_IN_TRANSIT", b2.category()),
                () -> assertEquals(TransitDecider.Decision.WAIT_IN_TRANSIT,
                        b2.decisions().get("0088006").decision()),
                () -> assertFalse(b2.conclusions().get(0).evidenceRefs().isEmpty(),
                        "证据定位逐件可点回"));
    }

    @Test
    @DisplayName("边界 2/3 部分缺字段：缺占用量的件进待人工，其余件照常出结论")
    void partialMissingFields() {
        List<BatchItem> batch = List.of(
                item("B1", "EQ-B1", "0088005", 1, ""),
                item("B2", "EQ-B2", "0088006", 1, ""),
                item("B3", "EQ-B3", "0088007", 1, ""));
        BatchEvaluator.BatchDataLoader loader = i -> {
            if (i.assetNo().equals("EQ-B2")) {
                // 缺占用量（reserved null）→ 判定内核拒判 RESERVED_MISSING。
                return List.of(rowFor(i, i.items().get(0).sku(), 2, null, ""));
            }
            return List.of(rowFor(i, i.items().get(0).sku(), 2, 1, ""));
        };

        BatchReport report = BatchEvaluator.evaluate(batch, loader);
        assertAll(
                () -> assertEquals(1, report.manualPending(), "缺字段的件进待人工确认"),
                () -> assertEquals(2, report.takeNow(), "其余件照常出结论"),
                () -> assertEquals(3, report.takeNow() + report.manualPending()),
                () -> assertEquals("MANUAL_PENDING", report.items().get(1).category()),
                () -> assertEquals(ReasonCode.RESERVED_MISSING,
                        report.items().get(1).conclusions().get(0).reason()),
                () -> assertEquals(Verdict.ACCEPT, report.items().get(0).conclusions().get(0).verdict()),
                () -> assertEquals(Verdict.ACCEPT, report.items().get(2).conclusions().get(0).verdict()));
    }

    @Test
    @DisplayName("边界 3/3 全部失败：三件全进待人工确认，失败原因逐件可查")
    void allFail() {
        List<BatchItem> batch = List.of(
                item("B1", "EQ-B1", "0088005", 1, ""),
                item("B2", "EQ-B2", "0088006", 1, ""),
                item("B3", "EQ-B3", "0088007", 1, ""));
        BatchEvaluator.BatchDataLoader loader = i -> {
            throw new BatchLoadException(i.itemId(), "库存接口超时");
        };

        BatchReport report = BatchEvaluator.evaluate(batch, loader);
        assertAll(
                () -> assertEquals(3, report.manualPending()),
                () -> assertEquals(0, report.takeNow() + report.waitInTransit() + report.needSubstitute()),
                () -> assertEquals(3, report.totalItems()),
                () -> report.items().forEach(s -> {
                    assertNotNull(s.failureReason(), "失败原因逐件可查");
                    assertTrue(s.failureReason().contains("库存接口超时"), s.failureReason());
                    assertEquals(0, s.conclusions().size(), "失败件不产出假结论");
                }));
    }

    @Test
    @DisplayName("单件失败隔离：一件取数炸掉，其余件结论不受牵连（中间结论不跨件共享）")
    void singleFailureIsolated() {
        List<BatchItem> batch = List.of(
                item("B1", "EQ-B1", "0088005", 1, ""),
                item("B2", "EQ-B2", "0088006", 1, ""),
                item("B3", "EQ-B3", "0088007", 1, ""));
        BatchEvaluator.BatchDataLoader loader = i -> {
            if (i.assetNo().equals("EQ-B2")) {
                throw new BatchLoadException(i.itemId(), "连接超时");
            }
            return List.of(rowFor(i, i.items().get(0).sku(), 2, 1, ""));
        };

        BatchReport report = BatchEvaluator.evaluate(batch, loader);
        assertAll(
                () -> assertEquals(1, report.manualPending()),
                () -> assertEquals(2, report.takeNow()),
                () -> assertEquals(Verdict.ACCEPT, report.items().get(0).conclusions().get(0).verdict()),
                () -> assertEquals(Verdict.ACCEPT, report.items().get(2).conclusions().get(0).verdict()),
                () -> assertTrue(report.items().get(1).failureReason().contains("连接超时")));
    }

    @Test
    @DisplayName("批量导出与单件导出同结构：单件是批量大小为 1 的特例，顶层键一致")
    void batchAndSingleShareStructure() {
        BatchReport single = BatchEvaluator.evaluate(
                List.of(item("B1", "EQ-B1", "0088005", 1, "")), healthyLoader());
        BatchReport batch = BatchEvaluator.evaluate(List.of(
                item("B1", "EQ-B1", "0088005", 1, ""),
                item("B2", "EQ-B2", "0088006", 1, ""),
                item("B3", "EQ-B3", "0088007", 1, "")), healthyLoader());

        String singleJson = BatchEvaluator.exportJson(single);
        String batchJson = BatchEvaluator.exportJson(batch);
        // 顶层结构一致：spec / summary / totalItems / takeNow / ... / items。
        List<String> topLevelKeys = List.of("\"spec\"", "\"summary\"", "\"totalItems\"",
                "\"takeNow\"", "\"waitInTransit\"", "\"needSubstitute\"", "\"manualPending\"", "\"items\"");
        assertAll(
                () -> topLevelKeys.forEach(k -> assertTrue(singleJson.contains(k), "单件导出缺 " + k)),
                () -> topLevelKeys.forEach(k -> assertTrue(batchJson.contains(k), "批量导出缺 " + k)),
                () -> assertEquals(1, single.totalItems()),
                () -> assertEquals(3, batch.totalItems()),
                () -> assertTrue(batchJson.contains("\"B2\"") && batchJson.contains("\"B3\"")));
        // 导出是合法可解析的 JSON 形态（键值对完整）。
        assertTrue(singleJson.trim().startsWith("{") && singleJson.trim().endsWith("}"));
    }

    @Test
    @DisplayName("分类优先级：同组内拒判件压过库存类（待人工确认最严重）")
    void manualPendingDominates() {
        BatchItem group = new BatchItem("B1", "WO-B1", "EQ-B1", "SN-B1", "BS-200", "A",
                "2026-11-01", "W1",
                List.of(new DemandRequest.DemandItem("0088005", 1),
                        new DemandRequest.DemandItem("0088006", 1)));
        BatchEvaluator.BatchDataLoader loader = i -> List.of(
                rowFor(i, "0088005", 2, 1, ""),
                // 0088006 资产不符 → REJECT（人工看）——同组另有一件可现取。
                new PartsSnapshot("WO-OTHER", "EQ-OTHER", "BS-200", "A", "SN-x", "0088006",
                        2, 1, "", "城东库", "2026-01-01", "2026-12-31", "示例医疗", "HT-1",
                        SourceRef.fileCell("batch-test.xlsx", null, 0, "备件料号", "0088006")));
        BatchReport report = BatchEvaluator.evaluate(List.of(group), loader);
        assertAll(
                () -> assertEquals(1, report.manualPending(), "组内有拒判件 → 整组待人工确认"),
                () -> assertEquals(0, report.takeNow()));
    }
}