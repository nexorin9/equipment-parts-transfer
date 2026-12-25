package io.hospital.eqparts.knowledge;

import io.hospital.eqparts.domain.Conclusion;
import io.hospital.eqparts.domain.SourceRef;
import io.hospital.eqparts.domain.Verdict;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 候选仲裁（Task 10，spec.md §8 责任边界）：**模型只出候选与草稿，
 * 确定性判定不可替代**；两者冲突时以确定性结论为准，并记录分歧。
 *
 * <p>仲裁结果三来源：
 * <ul>
 *   <li>{@code DETERMINISTIC} —— 判定内核已出结论（ACCEPT / REJECT / UNRESOLVED）；</li>
 *   <li>{@code MODEL_ONLY} —— 只有模型候选（如替代件建议），标「模型候选 · 待人工选型」，
 *       绝不因为模型说了就进写回清单；</li>
 *   <li>分歧（divergence）—— 模型候选与确定性结论相左时逐条留痕，供复盘。</li>
 * </ul>
 */
public final class CandidateArbitrator {

    public record ArbitratedCandidate(
            String sku,
            String origin,
            String note,
            List<SourceRef> refs) {
    }

    public record ArbitrationResult(
            List<ArbitratedCandidate> candidates,
            List<String> divergences) {
    }

    private CandidateArbitrator() {
    }

    public static ArbitrationResult arbitrate(List<Conclusion> deterministic,
                                              List<SemanticBridge.ModelCandidate> model) {
        Map<String, Conclusion> bySku = new LinkedHashMap<>();
        for (Conclusion c : deterministic) {
            bySku.put(c.sku(), c);
        }
        List<ArbitratedCandidate> merged = new ArrayList<>();
        List<String> divergences = new ArrayList<>();

        // 1) 确定性结论优先（顺序保持内核产出序 —— 全序可复现）。
        for (Conclusion c : deterministic) {
            merged.add(new ArbitratedCandidate(c.sku(), "DETERMINISTIC",
                    c.verdict().zh() + " · " + c.reason().zh(), c.evidenceRefs()));
        }

        // 2) 模型候选：已有确定性结论的件号 → 冲突检查；没有的 → MODEL_ONLY 提示。
        for (SemanticBridge.ModelCandidate m : model) {
            Conclusion existing = bySku.get(m.sku());
            if (existing == null) {
                merged.add(new ArbitratedCandidate(m.sku(), "MODEL_ONLY",
                        "模型候选 · 待人工选型（confidence=" + m.confidence() + "）"
                                + (SemanticBridge.SEMANTIC_UNAVAILABLE.equals(m.semanticState())
                                        ? " · 语义归因不可用" : ""),
                        m.evidenceRefs()));
                continue;
            }
            // 冲突：模型给了候选，确定性却判了 REJECT/UNRESOLVED → 以确定性为准并留痕。
            if (existing.verdict() != Verdict.ACCEPT) {
                divergences.add("件号 " + m.sku() + "：模型列为候选（" + m.reason() + "），"
                        + "确定性判定为「" + existing.verdict().zh() + "·" + existing.reason().zh()
                        + "」；以确定性为准，模型候选仅存档不进写回清单");
            }
        }
        return new ArbitrationResult(List.copyOf(merged), List.copyOf(divergences));
    }
}