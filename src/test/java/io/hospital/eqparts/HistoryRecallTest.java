package io.hospital.eqparts;

import io.hospital.eqparts.binding.BindingEngine;
import io.hospital.eqparts.domain.Conclusion;
import io.hospital.eqparts.domain.DemandRequest;
import io.hospital.eqparts.domain.PartsSnapshot;
import io.hospital.eqparts.domain.SourceRef;
import io.hospital.eqparts.domain.Verdict;
import io.hospital.eqparts.knowledge.DocumentSegment;
import io.hospital.eqparts.knowledge.HistoryRecall;
import io.hospital.eqparts.knowledge.HistoryRecall.RecallHit;
import io.hospital.eqparts.knowledge.HistoryRecall.RecallResult;
import io.hospital.eqparts.knowledge.KnowledgeIndex;
import io.hospital.eqparts.knowledge.SourceSegmenter;
import io.hospital.eqparts.knowledge.SourceType;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.LocalDate;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 历史结案工单同构件召回验收（Task 31，knowledge v3）：
 * 有同构历史 / 只有同机型不同后缀历史 / 无历史三类边界 +
 * 召回结果带工单号+结案日期+更换件号+库位 + 时间衰减标「历史参考 · 需核实」+
 * **开召回前后判定结论完全一致**（回归断言，历史只作提示不改判定）。
 */
class HistoryRecallTest {

    private static final String HISTORY_FILE = "历史结案工单汇编.txt";

    private static final String ORDER_1 = """
            工单号：WO-HIST-001
            机型：BS-200
            后缀：A
            故障现象：泵管泄漏报警
            实际更换件号：0088005
            取料库位：城东库·A区·1号架
            结案日期：2026-03-15
            """;

    private static final String ORDER_SUFFIX_B = """
            工单号：WO-HIST-002
            机型：BS-200
            后缀：B
            故障现象：泵管泄漏报警
            实际更换件号：0088005-B
            取料库位：城南库·B区·2号架
            结案日期：2026-04-20
            """;

    private static final String ORDER_STALE = """
            工单号：WO-HIST-003
            机型：BS-200
            后缀：A
            故障现象：泵管老化
            实际更换件号：0088005
            取料库位：城东库·A区·2号架
            结案日期：2019-06-01
            """;

    private static KnowledgeIndex indexWith(String... orderTexts) {
        KnowledgeIndex index = new KnowledgeIndex();
        for (String text : orderTexts) {
            for (DocumentSegment s : SourceSegmenter.segment(SourceType.HISTORY_ORDER,
                    HISTORY_FILE, text)) {
                index.add(s);
            }
        }
        return index;
    }

    @Test
    @DisplayName("边界 1/3 有同构历史：召回带工单号+结案日期+更换件号+库位，出处可点回原记录")
    void recallWithSameStructureHistory() {
        KnowledgeIndex index = indexWith(ORDER_1);
        RecallResult result = HistoryRecall.recall(index, "BS-200", "A", "泵管",
                LocalDate.of(2026, 11, 1));

        assertAll(
                () -> assertTrue(result.hasHistory()),
                () -> assertEquals(1, result.hits().size()),
                () -> assertTrue(result.banner().contains("只作候选提示，不改变判定结论"),
                        result.banner()));
        RecallHit hit = result.hits().get(0);
        assertAll(
                () -> assertEquals("WO-HIST-001", hit.woNo()),
                () -> assertEquals("2026-03-15", hit.closedAt()),
                () -> assertEquals("0088005", hit.swappedSku()),
                () -> assertEquals("城东库·A区·1号架", hit.pickLocation()),
                () -> assertFalse(hit.stale(), "2026 年结案不该超 5 年年限"),
                () -> assertNotNull(hit.sourceRef()),
                () -> assertEquals("WO-HIST-001", hit.sourceRef().rawValue(),
                        "出处点回工单号原记录"),
                () -> assertTrue(index.contains(hit.sourceRef()), "出处回核通过"),
                () -> assertTrue(hit.display().contains("WO-HIST-001")
                        && hit.display().contains("0088005")
                        && hit.display().contains("城东库"), hit.display()));
    }

    @Test
    @DisplayName("边界 2/3 只有同机型不同后缀历史：不算同构，诚实提示计数不编造")
    void onlySameModelDifferentSuffix() {
        KnowledgeIndex index = indexWith(ORDER_SUFFIX_B);
        RecallResult result = HistoryRecall.recall(index, "BS-200", "A", "泵管",
                LocalDate.of(2026, 11, 1));
        assertAll(
                () -> assertFalse(result.hasHistory(), "后缀不一致不得算同构命中"),
                () -> assertEquals(1, result.sameModelDifferentSuffixCount()),
                () -> assertTrue(result.banner().contains("无同构历史记录"), result.banner()),
                () -> assertTrue(result.banner().contains("后缀不一致"), result.banner()),
                () -> assertTrue(result.banner().contains("不得作为判定依据"), result.banner()));
    }

    @Test
    @DisplayName("边界 3/3 无历史：明确返回「无同构历史记录」，不编造相似案例")
    void noHistoryReturnsExplicitBanner() {
        KnowledgeIndex empty = new KnowledgeIndex();
        RecallResult result = HistoryRecall.recall(empty, "BS-200", "A", "泵管",
                LocalDate.of(2026, 11, 1));
        assertAll(
                () -> assertFalse(result.hasHistory()),
                () -> assertTrue(result.hits().isEmpty()),
                () -> assertEquals("无同构历史记录", result.banner()),
                () -> assertEquals(0, result.sameModelDifferentSuffixCount()));

        // 有历史但机型不符 → 同样明确无同构。
        KnowledgeIndex otherModel = indexWith(ORDER_1.replace("BS-200", "XS-800"));
        RecallResult r2 = HistoryRecall.recall(otherModel, "BS-200", "A", "泵管",
                LocalDate.of(2026, 11, 1));
        assertAll(
                () -> assertFalse(r2.hasHistory()),
                () -> assertEquals("无同构历史记录", r2.banner()));
    }

    @Test
    @DisplayName("时间衰减：超 5 年有效年限的记录标「历史参考 · 需核实」，不丢弃")
    void staleRecordsMarkedNotDropped() {
        KnowledgeIndex index = indexWith(ORDER_1, ORDER_STALE);
        RecallResult result = HistoryRecall.recall(index, "BS-200", "A", null,
                LocalDate.of(2026, 11, 1));
        RecallHit stale = result.hits().stream()
                .filter(h -> h.woNo().equals("WO-HIST-003")).findFirst().orElseThrow();
        RecallHit fresh = result.hits().stream()
                .filter(h -> h.woNo().equals("WO-HIST-001")).findFirst().orElseThrow();
        assertAll(
                () -> assertTrue(stale.stale(), "2019 年结案超 5 年 → 标 stale"),
                () -> assertTrue(stale.display().contains("历史参考 · 需核实"), stale.display()),
                () -> assertFalse(fresh.stale()),
                () -> assertFalse(fresh.display().contains("需核实")),
                () -> assertEquals(2, result.hits().size(), "stale 记录保留不丢弃"),
                () -> assertTrue(result.banner().contains("需核实"), result.banner()));
    }

    @Test
    @DisplayName("回归断言：开召回前后判定结论完全一致——历史只进候选提示，不改变任何判定")
    void recallDoesNotChangeVerdicts() {
        DemandRequest request = new DemandRequest("WO-NOW-001", "EQ-NOW-001", "SN-NOW-001",
                "BS-200", "A", "2026-11-01",
                List.of(new DemandRequest.DemandItem("0088005", 1)));
        PartsSnapshot row = new PartsSnapshot("WO-NOW-001", "EQ-NOW-001", "BS-200", "A",
                "SN-NOW-001", "0088005", 2, 1, "", "城东库·A区·1号架",
                "2026-01-01", "2026-12-31", "示例医疗", "HT-1",
                SourceRef.fileCell("库存导出.xlsx", "备件库存", 3, "备件料号", "0088005"));
        List<PartsSnapshot> inventory = List.of(row);

        // 先跑判定（无召回）。
        List<Conclusion> before = new BindingEngine("recall-test").evaluate(request, inventory);

        // 再开召回（同构历史在场），然后重跑判定。
        KnowledgeIndex index = indexWith(ORDER_1, ORDER_STALE);
        RecallResult recall = HistoryRecall.recall(index, "BS-200", "A", "泵管",
                LocalDate.of(2026, 11, 1));
        assertTrue(recall.hasHistory(), "前置：召回必须有命中才能谈「不改变判定」");
        List<Conclusion> after = new BindingEngine("recall-test").evaluate(request, inventory);

        assertAll(
                () -> assertEquals(before, after, "开召回前后判定结论完全一致"),
                () -> assertEquals(Verdict.ACCEPT, before.get(0).verdict()),
                // 召回命中不渗入结论的证据定位。
                () -> assertTrue(before.get(0).evidenceRefs().stream()
                        .noneMatch(r -> "WO-HIST-001".equals(r.rawValue())),
                        "历史工单号不得出现在结论出处里"),
                () -> assertTrue(recall.hits().stream()
                        .allMatch(h -> h.sourceRef() != null),
                        "召回只进候选提示列表（带出处），不进判定"));
    }
}