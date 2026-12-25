package io.hospital.eqparts;

import io.hospital.eqparts.binding.BindingEngine;
import io.hospital.eqparts.binding.EquivalentMerger;
import io.hospital.eqparts.domain.Conclusion;
import io.hospital.eqparts.domain.DemandRequest;
import io.hospital.eqparts.domain.PartsSnapshot;
import io.hospital.eqparts.domain.ReasonCode;
import io.hospital.eqparts.domain.SourceRef;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 等价件去重合并 + 候选排序验收（Task 23，binding v9）：
 * 同物异名三条合并为一条且来源定位全保留 / 同前缀不同物不合并 /
 * 排序全序可复现（同输入两次运行完全一致）/ 每条候选带排序理由。
 */
class EquivalentMergerTest {

    private static PartsSnapshot row(String sku, String location, int onHand, int reserved,
                                     String eta, int lineNo) {
        return new PartsSnapshot("WO-1", "EQ-1", "BS-200", "A", "SN-1", sku,
                onHand, reserved, eta, location, "2026-01-01", "2026-12-31", "示例医疗", "HT-1",
                SourceRef.fileCell("merger-test.xlsx", "备件库存", lineNo, "备件料号", sku));
    }

    @Test
    @DisplayName("件号规范化：去空格 / 全角转半角 / 大小写归一 / 包装单位换算")
    void normalizationCoversWritingVariants() {
        assertAll(
                () -> assertEquals("0088005", EquivalentMerger.equivalenceKey(" 0088005 ")),
                () -> assertEquals("0088005", EquivalentMerger.equivalenceKey("００８８００５")),
                () -> assertEquals("0088005", EquivalentMerger.equivalenceKey("0088005")),
                () -> assertEquals("ABC-123", EquivalentMerger.equivalenceKey("abc-123")),
                () -> assertEquals("ABC-123", EquivalentMerger.equivalenceKey(" ABC_123 ")),
                // 包装单位异文：BOX↔盒、EA/PCE/PCS↔支（同一单位的两种写法）。
                () -> assertEquals("0088005-盒", EquivalentMerger.equivalenceKey("0088005-BOX")),
                () -> assertEquals("0088005-盒", EquivalentMerger.equivalenceKey("0088005-盒")),
                () -> assertEquals("0088005-支", EquivalentMerger.equivalenceKey("0088005-EA")),
                () -> assertEquals("0088005-支", EquivalentMerger.equivalenceKey("0088005-pcs")));
    }

    @Test
    @DisplayName("同前缀不同物不合并：仅前缀相同不得判为同物")
    void samePrefixDifferentItemsNotMerged() {
        List<PartsSnapshot> rows = List.of(
                row("0088005", "城东库", 2, 1, "", 3),
                row("0088005-S", "城南库", 1, 0, "", 4),
                row("0088005-B", "城北库", 3, 1, "", 5));
        List<EquivalentMerger.MergedGroup> groups =
                EquivalentMerger.mergeAndSort(rows, null, null);
        assertAll(
                () -> assertEquals(3, groups.size(), "三个不同件号 = 三个候选，不得合并"),
                () -> assertEquals(3, groups.stream()
                        .map(EquivalentMerger.MergedGroup::equivalenceKey).distinct().count()));
    }

    @Test
    @DisplayName("同物异名三条合并为一条，且全部来源定位保留不丢")
    void threeWritingVariantsMergeIntoOne() {
        List<PartsSnapshot> rows = List.of(
                row("0088005-BOX", "城东库·A区", 2, 1, "", 3),
                row("0088005-盒", "城南库·B区", 1, 0, "", 4),
                row(" 0088005-Box ", "城北库·C区", 3, 2, "", 5));
        List<EquivalentMerger.MergedGroup> groups =
                EquivalentMerger.mergeAndSort(rows, null, null);
        assertAll(
                () -> assertEquals(1, groups.size(), "同物异名三条应合并为一条"),
                () -> assertEquals(3, groups.get(0).sourceRefs().size(), "来源定位全部保留"),
                () -> assertEquals(3, groups.get(0).rows().size()),
                () -> assertEquals(3, groups.get(0).rawVariants().size(), "三种写法都点名"),
                () -> assertTrue(groups.get(0).sortReason().contains("写法异名合并")
                        || groups.get(0).sortReason().contains("证据强度"),
                        groups.get(0).sortReason()));
    }

    @Test
    @DisplayName("同写法不同库位不合并：独立库存行保留地点信息（歧义选型要看得见的地点）")
    void sameWritingDifferentLocationsStaySeparate() {
        List<PartsSnapshot> rows = List.of(
                row("0088005", "城东库·A区", 2, 1, "", 3),
                row("0088005", "城南库·B区", 1, 0, "", 4));
        List<EquivalentMerger.MergedGroup> groups =
                EquivalentMerger.mergeAndSort(rows, null, null);
        assertAll(
                () -> assertEquals(2, groups.size(), "同一写法两行 = 两个独立候选"),
                () -> assertTrue(groups.stream().allMatch(g -> "独立库存行".equals(g.sortReason())
                        || g.sortReason().contains("独立") || g.sortReason().contains("证据强度"))));
    }

    @Test
    @DisplayName("排序全序可复现：同输入两次运行结果完全一致；每条候选带排序理由")
    void sortIsTotalOrderAndReproducible() {
        List<PartsSnapshot> rows = List.of(
                row("0088005", "城东库", 2, 1, "2026-11-05", 3),
                row("0088006", "城南库", 5, 0, "", 4),
                row("0088007", "城北库", 0, 0, "2026-11-01", 5),
                row("0088008", "城西库", 1, 1, "", 6));
        Map<String, Integer> evidence = Map.of("0088005", 3, "0088006", 1, "0088007", 2, "0088008", 1);

        List<EquivalentMerger.MergedGroup> first = EquivalentMerger.mergeAndSort(rows, evidence, null);
        List<EquivalentMerger.MergedGroup> second = EquivalentMerger.mergeAndSort(rows, evidence, null);
        assertEquals(first.stream().map(EquivalentMerger.MergedGroup::representativeSku).toList(),
                second.stream().map(EquivalentMerger.MergedGroup::representativeSku).toList(),
                "同输入两次运行排序必须完全一致");

        // 排序键：证据强度（3 路的 0088005 最前）→ 可用量 → 保修 → 到货 → 件号兜底。
        assertAll(
                () -> assertEquals("0088005", first.get(0).representativeSku(),
                        "证据强度 3 路应排最前"),
                () -> assertTrue(first.stream().allMatch(g -> !g.sortReason().isBlank()),
                        "每条候选带排序理由"),
                () -> assertTrue(first.get(0).sortReason().contains("证据强度 3 路"),
                        first.get(0).sortReason()));

        // 证据强度相同时以可用量降序。
        List<EquivalentMerger.MergedGroup> tied = EquivalentMerger.mergeAndSort(
                List.of(row("0088010", "A", 1, 0, "", 3), row("0088009", "B", 4, 0, "", 4)),
                Map.of("0088010", 1, "0088009", 1), null);
        assertEquals("0088009", tied.get(0).representativeSku(), "可用量 4 > 1 应排前");
    }

    @Test
    @DisplayName("引擎集成：前缀命中多行含写法异名 → 候选去重合并 + 排序理由进结论")
    void engineMergesAndSortsCandidates() {
        DemandRequest request = new DemandRequest("WO-1", "EQ-1", "SN-1", "BS-200", "A",
                "2026-11-01", List.of(new DemandRequest.DemandItem("0088", 1)));
        List<PartsSnapshot> rows = List.of(
                row("0088005-BOX", "城东库", 2, 1, "", 3),
                row("0088005-盒", "城南库", 1, 0, "", 4),
                row("0088006", "城北库", 3, 1, "", 5));
        Conclusion c = new BindingEngine("merger-test").evaluate(request, rows).get(0);
        assertAll(
                () -> assertEquals(ReasonCode.AMBIGUOUS_SKU, c.reason()),
                () -> assertTrue(c.detail().contains("命中 3 行"), c.detail()),
                () -> assertTrue(c.detail().contains("去重合并后 2 个候选"),
                        "3 行合并为 2 个候选（写法异名归一）：" + c.detail()),
                () -> assertTrue(c.detail().contains("排序理由"), "排序理由随候选落盘"),
                () -> assertTrue(c.evidenceRefs().size() >= 3, "全部来源定位保留"));
    }
}