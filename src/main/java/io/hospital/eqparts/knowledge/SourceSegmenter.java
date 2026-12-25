package io.hospital.eqparts.knowledge;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * 四类来源切段器（Task 30，knowledge v2）。
 *
 * <p>检索域 = 设备档案 + 厂商手册 + 历史结案工单 + 替代件清单 + 保修条款。
 * 每类来源按各自的自然结构切段，每段带行号级出处定位（文件 + 起止行 + 单号/条款号/字段名）：
 * <ul>
 *   <li>厂商手册：按**章节**切段（「第 X 章」/「# 标题」/「X.Y 小节」起新段）；</li>
 *   <li>历史结案工单：按**字段块**切段（「实际更换件号：」「取料库位：」等字段行各成一段）；</li>
 *   <li>替代件清单：按**行**切段（一行一个候选替代件）；</li>
 *   <li>保修条款：按**条**切段（「第 X 条」/「（X）」起新段）；</li>
 *   <li>设备档案：按字段切段（同字段块）。</li>
 * </ul>
 *
 * <p>保真纪律：段落原文**不截断、不改编码**——GB18030 生僻字货位名与
 * 超长段落（&gt; 2000 字）原样保存。
 */
public final class SourceSegmenter {

    private SourceSegmenter() {
    }

    /**
     * 按来源类型切段。
     *
     * @param type       来源类型
     * @param sourceFile 来源文件（出处定位的文件名）
     * @param rawText    原文（UTF-8 或 GB18030 解码后的文本；切段不改编码）
     */
    public static List<DocumentSegment> segment(SourceType type, String sourceFile, String rawText) {
        if (rawText == null || rawText.isBlank()) {
            return List.of();
        }
        String[] lines = rawText.split("\n", -1);
        return switch (type) {
            case VENDOR_MANUAL -> byChapter(lines, sourceFile);
            case HISTORY_ORDER -> byFieldBlock(lines, sourceFile);
            case ALTERNATIVE_LIST -> byLine(lines, sourceFile);
            case WARRANTY_CLAUSE -> byClause(lines, sourceFile);
            case DEVICE_PROFILE -> byFieldBlock(lines, sourceFile);
        };
    }

    /** 手册按章节：章节标题行起新段，段含标题直到下一标题前。 */
    private static List<DocumentSegment> byChapter(String[] lines, String file) {
        List<DocumentSegment> out = new ArrayList<>();
        int start = -1;
        String heading = null;
        for (int i = 0; i < lines.length; i++) {
            if (isChapterHeading(lines[i])) {
                if (start >= 0) {
                    out.add(seg(file, SourceType.VENDOR_MANUAL, heading, start, i - 1, lines));
                }
                start = i;
                heading = lines[i].trim();
            }
        }
        if (start >= 0) {
            out.add(seg(file, SourceType.VENDOR_MANUAL, heading, start, lines.length - 1, lines));
        }
        return out;
    }

    private static boolean isChapterHeading(String line) {
        String t = line.trim();
        return t.matches("^第[一二三四五六七八九十百0-9]+[章节篇].*")
                || t.matches("^#{1,3}\\s+\\S.*")
                || t.matches("^[0-9]+(\\.[0-9]+)*\\s+\\S.*");
    }

    /** 工单/档案按字段块：「字段名：值」行各成一段（locator = 字段名）。 */
    private static List<DocumentSegment> byFieldBlock(String[] lines, String file) {
        List<DocumentSegment> out = new ArrayList<>();
        for (int i = 0; i < lines.length; i++) {
            String t = lines[i].trim();
            if (t.isEmpty()) {
                continue;
            }
            int colon = t.indexOf('：');
            if (colon < 0) {
                colon = t.indexOf(':');
            }
            if (colon > 0 && colon <= 16) {
                String field = t.substring(0, colon).trim();
                out.add(seg(file, SourceType.HISTORY_ORDER, field, i, i, lines));
            }
        }
        return out;
    }

    /** 清单按行：每个非空行一段（locator = 「第 N 行」）。 */
    private static List<DocumentSegment> byLine(String[] lines, String file) {
        List<DocumentSegment> out = new ArrayList<>();
        for (int i = 0; i < lines.length; i++) {
            if (!lines[i].trim().isEmpty()) {
                out.add(seg(file, SourceType.ALTERNATIVE_LIST, "第 " + (i + 1) + " 行", i, i, lines));
            }
        }
        return out;
    }

    /** 条款按条：「第 X 条」/「（X）」起新段。 */
    private static List<DocumentSegment> byClause(String[] lines, String file) {
        List<DocumentSegment> out = new ArrayList<>();
        int start = -1;
        String heading = null;
        for (int i = 0; i < lines.length; i++) {
            String t = lines[i].trim();
            if (t.matches("^第[一二三四五六七八九十百0-9]+条.*") || t.matches("^（[0-9一二三四五六七八九十]+）.*")
                    || t.matches("^\\([0-9]+\\).*")) {
                if (start >= 0) {
                    out.add(seg(file, SourceType.WARRANTY_CLAUSE, heading, start, i - 1, lines));
                }
                start = i;
                heading = t.length() > 30 ? t.substring(0, 30) : t;
            }
        }
        if (start >= 0) {
            out.add(seg(file, SourceType.WARRANTY_CLAUSE, heading, start, lines.length - 1, lines));
        }
        return out;
    }

    /**
     * 组段：原文按行号原样拼接——**不截断**（保真：超长段落与生僻字原样保存）。
     */
    private static DocumentSegment seg(String file, SourceType type, String locator,
                                       int lineStart, int lineEnd, String[] lines) {
        int from = Math.max(0, lineStart);
        int to = Math.min(lines.length - 1, lineEnd);
        String text = String.join("\n", Arrays.copyOfRange(lines, from, to + 1));
        return new DocumentSegment(type, file, locator, from + 1, to + 1, text);
    }
}