package io.hospital.eqparts.knowledge;

/**
 * 检索域的一个分段：带行号级出处定位（文件 + 起止行 + 单号/条款号 locator）。
 *
 * <p>出处投影的锚点：每条结论的 evidenceRefs[] 必须能回指到某个分段的具体行，
 * 回指不上就判「出处不可核」并丢弃（Task 10 / Task 30 共用同一口径）。
 *
 * <p>保真纪律：GB18030 生僻字与超长段落（> 2000 字）原样保存，不截断、不改编码。
 */
public record DocumentSegment(
        SourceType sourceType,
        String sourceFile,
        String locator,
        int lineStart,
        int lineEnd,
        String text) {

    public DocumentSegment {
        if (sourceType == null) {
            throw new IllegalArgumentException("分段缺来源类型");
        }
        if (sourceFile == null || sourceFile.isBlank()) {
            throw new IllegalArgumentException("分段缺来源文件：" + locator);
        }
        if (text == null) {
            text = "";
        }
        if (lineEnd < lineStart) {
            lineEnd = lineStart;
        }
    }

    /** 人读的一行出处。 */
    public String display() {
        return sourceType.zh() + " · " + sourceFile
                + (locator == null || locator.isBlank() ? "" : " · " + locator)
                + " 第 " + lineStart + (lineEnd > lineStart ? ("-" + lineEnd) : "") + " 行";
    }
}