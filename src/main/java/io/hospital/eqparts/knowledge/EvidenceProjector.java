package io.hospital.eqparts.knowledge;

import io.hospital.eqparts.domain.SourceRef;

import java.util.ArrayList;
import java.util.List;

/**
 * 出处投影（Task 10，spec.md §11 knowledge 行：AgentMessage → 模型输入的投影语义
 * 改写为「结论 → 出处行号」的引用投影）。
 *
 * <p>纪律：每条结论的 evidenceRefs[] 由**确定性侧**生成并写入；
 * 模型产出的引用若无法回指到检索域的具体段落 → 该引用丢弃，
 * 并在结论上标「出处不可核」——引用不可核就不配出现在证据面板上。
 */
public final class EvidenceProjector {

    public record ProjectionResult(
            List<SourceRef> verified,
            List<SourceRef> discarded,
            boolean allVerified) {
    }

    private EvidenceProjector() {
    }

    /** 回核一组出处引用：能回指到索引分段的留下，不能的丢弃并点名。 */
    public static ProjectionResult project(List<SourceRef> refs, KnowledgeIndex index) {
        List<SourceRef> verified = new ArrayList<>();
        List<SourceRef> discarded = new ArrayList<>();
        for (SourceRef ref : refs) {
            if (index.contains(ref)) {
                verified.add(ref);
            } else {
                discarded.add(ref);
            }
        }
        return new ProjectionResult(List.copyOf(verified), List.copyOf(discarded),
                discarded.isEmpty());
    }

    /** 「出处不可核」的中文标注（进结论 detail，不用研发黑话）。 */
    public static String unverifiableNote(List<SourceRef> discarded) {
        if (discarded.isEmpty()) {
            return "";
        }
        return "出处不可核（" + discarded.size() + " 条引用回指不到原文段落，已丢弃）："
                + discarded.stream().map(SourceRef::display).reduce((a, b) -> a + "；" + b).orElse("");
    }

    // ------------------------------------------------------------------
    // Task 30：段级引用投影 + 随机抽样自动回核
    // ------------------------------------------------------------------

    /**
     * 段级出处引用：检索命中段 → SourceRef（文件 + 行号 + locator + 原文片段）。
     * 结论的 evidenceRefs[] 指向段级定位，点得回原文具体行。
     */
    public static SourceRef segmentRef(DocumentSegment s) {
        String snippet = s.text().length() > 60 ? s.text().substring(0, 60) + "…" : s.text();
        return SourceRef.fileCell(s.sourceFile(), s.sourceType().zh(), s.lineStart(),
                s.locator() == null || s.locator().isBlank() ? "原文" : s.locator(), snippet);
    }

    /** 抽样回核结果：ok=定位成功且原文片段一致；note 为中文说明。 */
    public record VerifyOutcome(SourceRef ref, boolean ok, String locatedDisplay, String note) {
    }

    /**
     * 引用自动回核：随机抽 sampleSize 条引用（**确定性 seed**，同输入同样本），
     * 自动回原文定位并比对原文片段；定位失败或片段不符 → 判「出处不可核」。
     *
     * <p>口径：rawValue 为原文精确片段（不带省略号）时按 contains 比对；
     * 段级引用（segmentRef 带省略号）回核时按去省略号后的前缀比对。
     */
    public static List<VerifyOutcome> verifySample(List<SourceRef> refs, KnowledgeIndex index,
                                                   int sampleSize, long seed) {
        List<SourceRef> shuffled = new ArrayList<>(refs);
        java.util.Collections.shuffle(shuffled, new java.util.Random(seed));
        List<SourceRef> sample = shuffled.stream()
                .limit(Math.min(sampleSize, shuffled.size())).toList();
        List<VerifyOutcome> out = new ArrayList<>();
        for (SourceRef ref : sample) {
            DocumentSegment located = index.locate(ref);
            if (located == null) {
                out.add(new VerifyOutcome(ref, false, null,
                        "出处不可核：回指不到原文段落（文件/行号/原值任一不合）"));
                continue;
            }
            String raw = ref.rawValue();
            boolean textOk;
            if (raw == null || raw.isBlank()) {
                textOk = true; // 只要求定位到段
            } else if (raw.endsWith("…")) {
                textOk = located.text().startsWith(raw.substring(0, raw.length() - 1));
            } else {
                textOk = located.text().contains(raw);
            }
            out.add(new VerifyOutcome(ref, textOk, located.display(),
                    textOk ? "回核成功：定位到 " + located.display() : "出处不可核：原文片段与定位段落不符"));
        }
        return out;
    }
}