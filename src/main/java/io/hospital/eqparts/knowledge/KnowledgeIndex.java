package io.hospital.eqparts.knowledge;

import io.hospital.eqparts.domain.SourceRef;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;

/**
 * 检索域索引（Task 10 基础版；Task 30 加四类来源切段器与自动回核）。
 *
 * <p>检索是**确定性**的：分词重合度打分，同分按出处定位字典序 ——
 * 同输入必得同序（复盘对得上）。模型只在这之上做语义桥接，
 * 不替代检索本身。
 */
public final class KnowledgeIndex {

    private final List<DocumentSegment> segments = new ArrayList<>();

    public void add(DocumentSegment segment) {
        segments.add(segment);
    }

    public int size() {
        return segments.size();
    }

    public List<DocumentSegment> byType(SourceType type) {
        return segments.stream().filter(s -> s.sourceType() == type).toList();
    }

    /** 关键词检索：分词重合度打分，确定性排序。 */
    public List<SearchHit> search(String query, int limit) {
        List<String> queryTokens = tokenize(query);
        if (queryTokens.isEmpty()) {
            return List.of();
        }
        List<SearchHit> hits = new ArrayList<>();
        for (DocumentSegment s : segments) {
            List<String> segTokens = tokenize(s.text());
            if (segTokens.isEmpty()) {
                continue;
            }
            long overlap = queryTokens.stream().filter(segTokens::contains).count();
            if (overlap == 0) {
                continue;
            }
            double score = (double) overlap / queryTokens.size();
            hits.add(new SearchHit(s, score, overlap));
        }
        hits.sort(Comparator.comparingDouble((SearchHit h) -> h.score()).reversed()
                .thenComparing(h -> h.segment().sourceFile())
                .thenComparingInt(h -> h.segment().lineStart()));
        return hits.stream().limit(limit).toList();
    }

    /**
     * 出处回核：一个 SourceRef 能否回指到本索引的某个分段。
     * 口径：同文件 + 行号落段内（row=0 的非文件出处按原值包含判定）+ 原值被段落包含。
     */
    public boolean contains(SourceRef ref) {
        return locate(ref) != null;
    }

    /**
     * 出处定位（Task 30）：SourceRef → 它点到的具体分段；找不到返回 null。
     * 与 {@link #contains} 同口径，但返回段本体供原文片段比对。
     */
    public DocumentSegment locate(SourceRef ref) {
        if (ref == null || ref.sourceFile() == null || ref.sourceFile().isBlank()) {
            return null;
        }
        for (DocumentSegment s : segments) {
            if (!s.sourceFile().equals(ref.sourceFile())) {
                continue;
            }
            boolean lineOk = ref.row() <= 0
                    || (ref.row() >= s.lineStart() && ref.row() <= s.lineEnd());
            boolean valueOk = ref.rawValue() == null || ref.rawValue().isBlank()
                    || s.text().contains(ref.rawValue())
                    // 段级引用的原文片段带省略号（>60 字截断）：按前缀比对。
                    || (ref.rawValue().endsWith("…") && s.text().startsWith(
                            ref.rawValue().substring(0, ref.rawValue().length() - 1)));
            if (lineOk && valueOk) {
                return s;
            }
        }
        return null;
    }

    public record SearchHit(DocumentSegment segment, double score, long overlap) {
    }

    /**
     * 分词：拉丁词按空白/标点切，CJK 按字与双字组合切（无外部依赖的确定性做法）。
     */
    static List<String> tokenize(String text) {
        List<String> tokens = new ArrayList<>();
        if (text == null) {
            return tokens;
        }
        StringBuilder latin = new StringBuilder();
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (c >= 'a' && c <= 'z' || c >= 'A' && c <= 'Z' || c >= '0' && c <= '9'
                    || c == '-' || c == '_') {
                latin.append(Character.toLowerCase(c));
                continue;
            }
            if (latin.length() > 0) {
                tokens.add(latin.toString());
                latin.setLength(0);
            }
            if (c >= '\u4e00' && c <= '\u9fff') {
                tokens.add(String.valueOf(c));
                if (i + 1 < text.length()) {
                    char next = text.charAt(i + 1);
                    if (next >= '\u4e00' && next <= '\u9fff') {
                        tokens.add(text.substring(i, i + 2));
                    }
                }
            }
        }
        if (latin.length() > 0) {
            tokens.add(latin.toString());
        }
        return tokens;
    }
}