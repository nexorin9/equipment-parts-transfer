package io.hospital.eqparts;

import io.hospital.eqparts.domain.SourceRef;
import io.hospital.eqparts.knowledge.DocumentSegment;
import io.hospital.eqparts.knowledge.EvidenceProjector;
import io.hospital.eqparts.knowledge.KnowledgeIndex;
import io.hospital.eqparts.knowledge.SourceSegmenter;
import io.hospital.eqparts.knowledge.SourceType;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 四类来源分段 + 行号级出处投影验收（Task 30，knowledge v2）：
 * 四类来源各产出一段带 sourceRef 的命中 / 10 条随机引用回指比对全部定位成功 /
 * 定位失败判「出处不可核」且引用被丢弃 / GB18030 生僻字与超长段落保真 /
 * 引用与确定性判定解耦。
 */
class KnowledgeSegmentationTest {

    private static final String MANUAL = "厂商手册-BS200.md";
    private static final String ORDER = "历史工单-WO-001.txt";
    private static final String LIST = "替代件清单.txt";
    private static final String CLAUSES = "保修条款.txt";

    private static final String MANUAL_TEXT = """
            第一章 总则
            本手册适用于 BS-200 型生化分析仪的备件更换。
            第二章 泵管更换
            泵管件号 0088005，更换周期 12 个月，需两人操作。
            第三章 光路清洁
            光路组件件号 0088006，季度清洁。
            """;

    private static final String ORDER_TEXT = """
            工单号：WO-001
            机型：BS-200
            实际更换件号：0088005
            取料库位：城东库·A区·1号架
            结案日期：2026-03-15
            """;

    private static final String LIST_TEXT = """
            0088005-GB 兼容 BS-200 泵管（厂商声明）
            0088005-S 不兼容（装不上反例）
            0088006 光路组件（历史换件 2 次）
            """;

    private static final String CLAUSES_TEXT = """
            第一条 整机保修 12 个月，自验收日起算。
            第二条 泵管等易损件保修 6 个月。
            第三条 人为损坏不在保修范围。
            """;

    private static KnowledgeIndex fullIndex() {
        KnowledgeIndex index = new KnowledgeIndex();
        for (DocumentSegment s : SourceSegmenter.segment(SourceType.VENDOR_MANUAL, MANUAL, MANUAL_TEXT)) {
            index.add(s);
        }
        for (DocumentSegment s : SourceSegmenter.segment(SourceType.HISTORY_ORDER, ORDER, ORDER_TEXT)) {
            index.add(s);
        }
        for (DocumentSegment s : SourceSegmenter.segment(SourceType.ALTERNATIVE_LIST, LIST, LIST_TEXT)) {
            index.add(s);
        }
        for (DocumentSegment s : SourceSegmenter.segment(SourceType.WARRANTY_CLAUSE, CLAUSES, CLAUSES_TEXT)) {
            index.add(s);
        }
        return index;
    }

    @Test
    @DisplayName("四类来源切段：手册按章节 / 工单按字段块 / 清单按行 / 条款按条，各段带行号级出处")
    void fourSourceTypesSegmentCorrectly() {
        List<DocumentSegment> chapters =
                SourceSegmenter.segment(SourceType.VENDOR_MANUAL, MANUAL, MANUAL_TEXT);
        List<DocumentSegment> fields =
                SourceSegmenter.segment(SourceType.HISTORY_ORDER, ORDER, ORDER_TEXT);
        List<DocumentSegment> lines =
                SourceSegmenter.segment(SourceType.ALTERNATIVE_LIST, LIST, LIST_TEXT);
        List<DocumentSegment> clauses =
                SourceSegmenter.segment(SourceType.WARRANTY_CLAUSE, CLAUSES, CLAUSES_TEXT);

        assertAll(
                () -> assertEquals(3, chapters.size(), "手册三章 = 三段"),
                () -> assertTrue(chapters.get(1).locator().contains("第二章"),
                        "章节 locator：" + chapters.get(1).locator()),
                () -> assertTrue(chapters.get(1).lineStart() > chapters.get(0).lineStart(),
                        "行号递增"),
                () -> assertEquals(5, fields.size(), "工单五个字段块 = 五段"),
                () -> assertTrue(fields.stream().anyMatch(f -> "实际更换件号".equals(f.locator()))),
                () -> assertTrue(fields.stream().anyMatch(f -> "取料库位".equals(f.locator()))),
                () -> assertEquals(3, lines.size(), "清单三行 = 三段"),
                () -> assertTrue(lines.get(0).locator().contains("第 1 行")),
                () -> assertEquals(3, clauses.size(), "条款三条 = 三段"),
                () -> assertTrue(clauses.get(1).locator().contains("第二条"),
                        "条款 locator：" + clauses.get(1).locator()));
        // 每段带 sourceRef 要素：文件 + 行号 + locator + 原文。
        for (DocumentSegment s : chapters) {
            assertAll(
                    () -> assertEquals(MANUAL, s.sourceFile()),
                    () -> assertTrue(s.lineStart() >= 1),
                    () -> assertFalse(s.text().isBlank()));
        }
    }

    @Test
    @DisplayName("命中与引用：检索命中段 → 段级 SourceRef（文件+行号+原文片段）可回指")
    void hitsProduceSegmentLevelRefs() {
        KnowledgeIndex index = fullIndex();
        var hits = index.search("泵管 更换", 5);
        assertFalse(hits.isEmpty(), "应检索到泵管相关段");
        for (var hit : hits) {
            SourceRef ref = EvidenceProjector.segmentRef(hit.segment());
            assertAll(
                    () -> assertNotNull(ref),
                    () -> assertEquals(hit.segment().sourceFile(), ref.sourceFile()),
                    () -> assertEquals(hit.segment().lineStart(), ref.row()),
                    () -> assertTrue(index.contains(ref), "段级引用必须回指得到：" + ref.display()));
        }
        // 工单字段块命中：取料库位段。
        var locHits = index.search("取料库位", 3);
        assertFalse(locHits.isEmpty());
        assertTrue(locHits.stream().anyMatch(h -> h.segment().locator().contains("取料库位")));
    }

    @Test
    @DisplayName("10 条随机引用回指比对：确定性抽样，全部定位成功且原文片段一致")
    void randomSampleVerificationAllPass() {
        KnowledgeIndex index = fullIndex();
        // 造 12 条精确引用（原文片段不带省略号）。
        List<SourceRef> refs = new ArrayList<>();
        for (DocumentSegment s : index.byType(SourceType.VENDOR_MANUAL)) {
            refs.add(SourceRef.fileCell(MANUAL, "厂商手册", s.lineStart(), s.locator(),
                    s.text().lines().findFirst().orElse("")));
        }
        for (DocumentSegment s : index.byType(SourceType.HISTORY_ORDER)) {
            refs.add(SourceRef.fileCell(ORDER, "历史结案工单", s.lineStart(), s.locator(),
                    s.text().lines().findFirst().orElse("")));
        }
        for (DocumentSegment s : index.byType(SourceType.ALTERNATIVE_LIST)) {
            refs.add(SourceRef.fileCell(LIST, "替代件清单", s.lineStart(), s.locator(),
                    s.text().lines().findFirst().orElse("")));
        }
        for (DocumentSegment s : index.byType(SourceType.WARRANTY_CLAUSE)) {
            refs.add(SourceRef.fileCell(CLAUSES, "保修条款", s.lineStart(), s.locator(),
                    s.text().lines().findFirst().orElse("")));
        }
        assertTrue(refs.size() >= 10, "样本池至少 10 条");

        List<EvidenceProjector.VerifyOutcome> first =
                EvidenceProjector.verifySample(refs, index, 10, 42L);
        List<EvidenceProjector.VerifyOutcome> second =
                EvidenceProjector.verifySample(refs, index, 10, 42L);
        assertAll(
                () -> assertEquals(10, first.size(), "抽 10 条"),
                () -> assertTrue(first.stream().allMatch(EvidenceProjector.VerifyOutcome::ok),
                        "10 条随机引用全部定位成功：" + first),
                () -> assertTrue(first.stream().allMatch(o -> o.note().contains("回核成功"))),
                () -> assertEquals(
                        first.stream().map(EvidenceProjector.VerifyOutcome::ref).toList(),
                        second.stream().map(EvidenceProjector.VerifyOutcome::ref).toList(),
                        "同 seed 抽样可复现"));
    }

    @Test
    @DisplayName("定位失败：错误文件/越界行号/不符片段 → 「出处不可核」且引用被丢弃")
    void locationFailureMarksUnverifiableAndDiscards() {
        KnowledgeIndex index = fullIndex();
        List<SourceRef> bad = List.of(
                SourceRef.fileCell("不存在的文件.md", null, 1, "x", "泵管"),
                SourceRef.fileCell(MANUAL, null, 9999, "x", "泵管"),
                SourceRef.fileCell(MANUAL, null, 2, "x", "这段原文里没有"));

        EvidenceProjector.ProjectionResult result = EvidenceProjector.project(bad, index);
        assertAll(
                () -> assertFalse(result.allVerified()),
                () -> assertEquals(3, result.discarded().size(), "三条全丢"),
                () -> assertTrue(result.verified().isEmpty()));
        String note = EvidenceProjector.unverifiableNote(result.discarded());
        assertTrue(note.contains("出处不可核"), note);

        // 抽样回核同样判不可核。
        List<EvidenceProjector.VerifyOutcome> outcomes =
                EvidenceProjector.verifySample(bad, index, 3, 7L);
        assertTrue(outcomes.stream().noneMatch(EvidenceProjector.VerifyOutcome::ok));
        assertTrue(outcomes.stream().allMatch(o -> o.note().contains("出处不可核")));
    }

    @Test
    @DisplayName("保真：GB18030 生僻字货位名与超长段落（>2000 字）不截断不破坏")
    void fidelityForRareCharsAndLongParagraphs() {
        // 超长段落：2500 字 + 生僻字货位。
        StringBuilder longText = new StringBuilder("第五章 库位说明\n");
        longText.append("泵管存放于城东库·龘区·靐号架，");
        while (longText.length() < 2500) {
            longText.append("保真内容段落填充");
        }
        String raw = longText.toString();
        List<DocumentSegment> segments =
                SourceSegmenter.segment(SourceType.VENDOR_MANUAL, "手册-保真.md", raw);
        assertFalse(segments.isEmpty());
        String joined = String.join("\n", segments.stream().map(DocumentSegment::text).toList());
        assertAll(
                () -> assertTrue(joined.contains("龘") && joined.contains("靐"),
                        "GB18030 生僻字货位名原样保存"),
                () -> assertTrue(joined.length() >= raw.length() - 5,
                        "超长段落不截断（原 " + raw.length() + " 字，段合计 " + joined.length() + "）"),
                () -> segments.stream().allMatch(s -> s.text().length() <= raw.length()),
                () -> assertTrue(segments.stream().anyMatch(s -> s.text().length() > 2000),
                        "存在 >2000 字段落且完整"));

        // 索引回核对超长段同样保真。
        KnowledgeIndex index = new KnowledgeIndex();
        segments.forEach(index::add);
        SourceRef ref = SourceRef.fileCell("手册-保真.md", null,
                segments.get(segments.size() - 1).lineStart(), "库位", "城东库·龘区·靐号架");
        assertTrue(index.contains(ref), "生僻字货位引用回指成功");
    }

    @Test
    @DisplayName("引用与确定性判定解耦：模型给的引用回指不上就丢，确定性结论的引用由代码生成不受影响")
    void modelRefsDecoupledFromDeterministic() {
        KnowledgeIndex index = fullIndex();
        // 模型侧：语义桥接候选带了一个回指不上的引用（模型幻觉）。
        SourceRef hallucinated = SourceRef.fileCell(MANUAL, null, 2, "x", "0099999 兼容");
        // 确定性侧：结论的引用由代码从库存行生成（文件 + 行号 + 原值）。
        SourceRef deterministic = SourceRef.fileCell(ORDER, null, 3, "实际更换件号", "0088005");

        EvidenceProjector.ProjectionResult modelSide =
                EvidenceProjector.project(List.of(hallucinated), index);
        EvidenceProjector.ProjectionResult detSide =
                EvidenceProjector.project(List.of(deterministic), index);
        assertAll(
                () -> assertFalse(modelSide.allVerified(), "模型幻觉引用必须被丢"),
                () -> assertEquals(1, modelSide.discarded().size()),
                () -> assertTrue(detSide.allVerified(), "确定性引用由代码生成，回指得上"),
                () -> assertTrue(index.contains(deterministic)));
    }
}