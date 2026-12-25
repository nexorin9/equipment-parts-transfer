package io.hospital.eqparts.domain;

/**
 * 出处引用：每条结论都必须能点回来源的具体位置。
 *
 * <p>来源可以是院内导出文件（文件 + 工作表 + 行号 + 字段 + 原值），
 * 也可以是工单请求（文件 + 字段 + 原值）。行号一律为 Excel 的 1 基行号，
 * 便于工程师直接翻到那一行核对。
 */
public record SourceRef(
        String sourceFile,
        String sheet,
        int row,
        String field,
        String rawValue) {

    public SourceRef {
        // 源格是空的就记空串，不留 null：出处要能直接印给人看。
        if (rawValue == null) {
            rawValue = "";
        }
        if (sourceFile == null) {
            sourceFile = "";
        }
        if (field == null) {
            field = "";
        }
    }

    public static SourceRef fileCell(String file, String sheet, int row, String field, String rawValue) {
        return new SourceRef(file, sheet, row, field, rawValue);
    }

    public static SourceRef jsonField(String file, String field, String rawValue) {
        return new SourceRef(file, null, 0, field, rawValue);
    }

    /** 同一行的另一个字段：沿用文件、工作表与行号，换字段名与原值。 */
    public SourceRef at(String field, String rawValue) {
        return new SourceRef(sourceFile, sheet, row, field, rawValue);
    }

    /** 给人看的一行：文件 · 行号 · 字段 = 原值。 */
    public String display() {
        String where = sheet == null || sheet.isBlank()
                ? sourceFile
                : sourceFile + " / " + sheet;
        String rowPart = row > 0 ? (" 第 " + row + " 行") : "";
        return where + rowPart + " · " + field + " = " + (rawValue == null ? "" : rawValue);
    }
}
