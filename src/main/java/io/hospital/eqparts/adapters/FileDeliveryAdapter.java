package io.hospital.eqparts.adapters;

import io.hospital.eqparts.domain.PartsSnapshot;
import io.hospital.eqparts.domain.SourceRef;
import io.hospital.eqparts.domain.TextNormalizer;
import org.apache.poi.ss.usermodel.Cell;
import org.apache.poi.ss.usermodel.CellType;
import org.apache.poi.ss.usermodel.DataFormatter;
import org.apache.poi.ss.usermodel.Row;
import org.apache.poi.ss.usermodel.Sheet;
import org.apache.poi.ss.usermodel.Workbook;
import org.apache.poi.ss.usermodel.WorkbookFactory;
import org.apache.poi.ss.util.CellRangeAddress;

import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.Charset;
import java.nio.charset.CharsetDecoder;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 文件投递形态的取数适配器：读院内 Excel / CSV 导出的备件库存表（inbox/wo/*.xlsx|csv）。
 *
 * <p>院内导出的真实样子：两行表头（第一行是合并的区段标题，第二行才是字段名）、
 * 同一台机器的多个料号共用一段合并单元格、件号列有时被 Excel 当成数字
 * （前导零当场丢掉）、在库量偶尔是空的、库位名里有生僻字、合同号可能有几百字。
 * 这个适配器把这些都当正常输入处理，不静默丢字段、不截断长字段。
 *
 * <p>编码（Task 34 深化）：{@code $FILE_ENCODING} 强制指定优先；否则自动探测
 * （BOM → UTF-8；严格 UTF-8 解码失败 → GB18030）。生僻字货位名原样保真。
 */
public final class FileDeliveryAdapter {

    /** 优先读这张工作表；没有就退回第一个工作表。 */
    public static final String PREFERRED_SHEET = "备件库存";

    private static final int HEADER_SEARCH_DEPTH = 10;

    /** 强制编码（$FILE_ENCODING）；null/空 = 自动探测。测试可注入。 */
    private final String forcedEncoding;

    /**
     * 字段 → 表头别名（内置 + 配置文件合并）。
     * Task 34：列名映射表配置化——$COLUMN_MAPPING_FILE 指向 JSON：
     * <pre>
     * {"字段名": ["别名1", "别名2"],  或  "别名": "字段名"}
     * </pre>
     * 院内模板改版（列改名）时改配置不改代码；配置读不了 → 明确失败不静默回落。
     */
    private final Map<String, List<String>> headerAliases;

    public FileDeliveryAdapter() {
        this(System.getenv("FILE_ENCODING"), System.getenv("COLUMN_MAPPING_FILE"));
    }

    public FileDeliveryAdapter(String forcedEncoding) {
        this(forcedEncoding, null);
    }

    public FileDeliveryAdapter(String forcedEncoding, String mappingFile) {
        this.forcedEncoding = forcedEncoding;
        this.headerAliases = loadAliases(mappingFile);
    }

    /** 内置别名表（基线）。 */
    private static final Map<String, List<String>> HEADER_ALIASES = new LinkedHashMap<>();

    static {
        HEADER_ALIASES.put("woNo", List.of("工单号", "工单编号", "wonum", "workorderno"));
        HEADER_ALIASES.put("assetNo", List.of("资产编号", "设备编号", "assetno"));
        HEADER_ALIASES.put("model", List.of("机型", "设备型号", "model"));
        HEADER_ALIASES.put("suffix", List.of("后缀", "后缀版本", "suffix"));
        HEADER_ALIASES.put("serialNo", List.of("序列号", "出厂序列号", "serialno"));
        HEADER_ALIASES.put("sku", List.of("备件料号", "料号", "件号", "sku"));
        HEADER_ALIASES.put("onHand", List.of("在库量", "在库数量", "现存量", "onhand"));
        HEADER_ALIASES.put("reserved", List.of("已占用", "占用量", "reserved"));
        HEADER_ALIASES.put("inTransitEta", List.of("在途到货", "在途eta", "到货日期", "intransiteta"));
        HEADER_ALIASES.put("location", List.of("库位", "库位名称", "location"));
        HEADER_ALIASES.put("warrantyFrom", List.of("保修起", "保修起始", "warrantyfrom"));
        HEADER_ALIASES.put("warrantyTo", List.of("保修止", "保修截止", "warrantyto"));
        HEADER_ALIASES.put("vendor", List.of("承保厂商", "厂商", "vendor"));
        HEADER_ALIASES.put("contractNo", List.of("合同号", "保修合同号", "contractno"));
    }

    /** 缺这几列就没法做绑定判定，直接拒。 */
    private static final List<String> REQUIRED_FIELDS = List.of(
            "woNo", "assetNo", "model", "suffix", "serialNo", "sku", "onHand", "location");

    /**
     * 加载列名映射配置（Task 34）：内置别名 + 配置文件合并。
     * 配置 JSON 两种写法都认：{@code {"字段名": ["别名",...]}} 与
     * {@code {"别名": "字段名"}}。文件不存在 → 只用内置；读不了/解析不了 →
     * 明确失败（SOURCE_CORRUPT），不静默回落——配置错了要让人知道。
     */
    public static Map<String, List<String>> loadAliases(String mappingFile) {
        Map<String, List<String>> merged = new LinkedHashMap<>();
        for (Map.Entry<String, List<String>> e : HEADER_ALIASES.entrySet()) {
            merged.put(e.getKey(), new ArrayList<>(e.getValue()));
        }
        if (mappingFile == null || mappingFile.isBlank()) {
            return merged;
        }
        Path path = Path.of(mappingFile);
        if (!Files.exists(path)) {
            throw HttpProblem.of(ProblemSlugs.SOURCE_NOT_FOUND, "列名映射配置不存在",
                    mappingFile, "请确认 $COLUMN_MAPPING_FILE 指向的配置文件已投递");
        }
        com.fasterxml.jackson.databind.JsonNode root;
        try {
            root = new com.fasterxml.jackson.databind.ObjectMapper()
                    .readTree(Files.readString(path, StandardCharsets.UTF_8));
        } catch (IOException e) {
            // 配置读不了/解析不了（JsonProcessingException 亦属 IOException）→
            // 明确失败，不静默回落（配置错了要让人知道）。
            throw HttpProblem.of(ProblemSlugs.SOURCE_CORRUPT, "列名映射配置读不了",
                    "列名映射配置解析失败：" + e.getMessage(),
                    "请检查配置 JSON 是否合法（字段名 → 别名数组，或别名 → 字段名）");
        }
        if (!root.isObject()) {
            throw HttpProblem.of(ProblemSlugs.SOURCE_CORRUPT, "列名映射配置格式不对",
                    "顶层必须是 JSON 对象", "请检查配置 JSON 结构");
        }
        var fields = Map.copyOf(HEADER_ALIASES);
        root.fields().forEachRemaining(e -> {
            String key = e.getKey();
            com.fasterxml.jackson.databind.JsonNode value = e.getValue();
            if (fields.containsKey(key)) {
                // {"字段名": ["别名",...]} 或 {"字段名": "别名"}
                List<String> aliases = merged.computeIfAbsent(key, k -> new ArrayList<>());
                if (value.isArray()) {
                    value.forEach(v -> aliases.add(v.asText()));
                } else {
                    aliases.add(value.asText());
                }
            } else if (value.isTextual()) {
                // {"别名": "字段名"}
                merged.computeIfAbsent(value.asText(), k -> new ArrayList<>()).add(key);
            }
        });
        return merged;
    }

    private final DataFormatter formatter = new DataFormatter();

    public List<PartsSnapshot> read(Path file) {
        if (file == null || !Files.exists(file)) {
            throw HttpProblem.of(ProblemSlugs.SOURCE_NOT_FOUND, "找不到备件导出文件",
                    file == null ? "未指定文件路径" : file.toString(),
                    "请确认导出目录与文件名，或让库管重新投递一次");
        }
        String name = file.getFileName().toString().toLowerCase();
        if (name.endsWith(".csv")) {
            return readCsv(file);
        }
        if (name.endsWith(".xlsx") || name.endsWith(".xls")) {
            return readExcel(file);
        }
        throw HttpProblem.of(ProblemSlugs.SOURCE_CORRUPT, "不支持的投递格式",
                file.toString() + " 不是 .xlsx / .xls / .csv",
                "请让库管按标准模板导出 Excel 或 CSV");
    }

    private List<PartsSnapshot> readExcel(Path file) {
        try (InputStream in = Files.newInputStream(file);
             Workbook wb = WorkbookFactory.create(in)) {
            Sheet sheet = pickSheet(wb);
            int headerRow = findHeaderRow(sheet);
            if (headerRow < 0) {
                throw HttpProblem.of(ProblemSlugs.FILE_HEADER_NOT_FOUND, "认不出表头",
                        "前 " + HEADER_SEARCH_DEPTH + " 行里没找到「备件料号」列",
                        "请确认这是备件库存导出表，不是别的表");
            }
            Map<String, Integer> cols = mapColumns(sheet.getRow(headerRow));
            requireColumns(cols);
            Map<Integer, Map<Integer, String>> merged = collectMergedValues(sheet, headerRow);
            return readRows(file, sheet, headerRow, cols, merged);
        } catch (IOException e) {
            throw HttpProblem.of(ProblemSlugs.SOURCE_CORRUPT, "导出文件读不了",
                    e.getMessage(),
                    "请确认文件没有损坏、没有被 Excel 独占锁定");
        }
    }

    private Sheet pickSheet(Workbook wb) {
        Sheet preferred = wb.getSheet(PREFERRED_SHEET);
        if (preferred != null) {
            return preferred;
        }
        if (wb.getNumberOfSheets() == 0) {
            throw HttpProblem.of(ProblemSlugs.SOURCE_EMPTY, "导出文件里没有工作表",
                    "工作簿为空", "请让库管重新导出");
        }
        return wb.getSheetAt(0);
    }

    /**
     * 表头行 = 前 HEADER_SEARCH_DEPTH 行里**含任一必需字段别名**的行
     * （两行表头时它落在第二行）。只含无关列的表 → 认不出表头；
     * 表头认得出但缺必需列 → 由 requireColumns 报「缺列」并点名缺哪列
     * （与接口 / 库视图两路同一 slug，Task 7 一致性要求）。
     */
    private int findHeaderRow(Sheet sheet) {
        int last = Math.min(sheet.getLastRowNum(), HEADER_SEARCH_DEPTH - 1);
        for (int r = 0; r <= last; r++) {
            Row row = sheet.getRow(r);
            if (row == null) {
                continue;
            }
            for (int c = 0; c < row.getLastCellNum(); c++) {
                String text = normalizeHeader(formatter.formatCellValue(row.getCell(c)));
                if (isHeaderAlias(text)) {
                    return r;
                }
            }
        }
        return -1;
    }

    private boolean isHeaderAlias(String normalizedText) {
        for (List<String> aliases : headerAliases.values()) {
            if (aliases.contains(normalizedText)) {
                return true;
            }
        }
        return false;
    }

    private Map<String, Integer> mapColumns(Row headerRow) {
        Map<String, Integer> cols = new HashMap<>();
        for (int c = 0; c < headerRow.getLastCellNum(); c++) {
            String text = normalizeHeader(formatter.formatCellValue(headerRow.getCell(c)));
            if (text.isEmpty()) {
                continue;
            }
            for (Map.Entry<String, List<String>> e : headerAliases.entrySet()) {
                if (e.getValue().contains(text)) {
                    cols.putIfAbsent(e.getKey(), c);
                    break;
                }
            }
        }
        return cols;
    }

    private void requireColumns(Map<String, Integer> cols) {
        List<String> missing = new ArrayList<>();
        for (String field : REQUIRED_FIELDS) {
            if (!cols.containsKey(field)) {
                missing.add(headerLabel(field));
            }
        }
        if (!missing.isEmpty()) {
            throw HttpProblem.of(ProblemSlugs.SOURCE_MISSING_COLUMN, "导出表缺列",
                    "缺少：" + String.join("、", missing),
                    "请让库管按标准模板导出，或在列名映射表里补上映射");
        }
    }

    /** 合并单元格：同一台机器的多个料号共用一段，值只写在左上角那格。 */
    private Map<Integer, Map<Integer, String>> collectMergedValues(Sheet sheet, int headerRow) {
        Map<Integer, Map<Integer, String>> merged = new HashMap<>();
        for (CellRangeAddress region : sheet.getMergedRegions()) {
            if (region.getFirstRow() <= headerRow) {
                continue;
            }
            Row first = sheet.getRow(region.getFirstRow());
            String value = first == null ? "" : formatter.formatCellValue(first.getCell(region.getFirstColumn()));
            for (int r = region.getFirstRow(); r <= region.getLastRow(); r++) {
                for (int c = region.getFirstColumn(); c <= region.getLastColumn(); c++) {
                    merged.computeIfAbsent(c, k -> new HashMap<>()).put(r, value);
                }
            }
        }
        return merged;
    }

    private List<PartsSnapshot> readRows(
            Path file, Sheet sheet, int headerRow, Map<String, Integer> cols,
            Map<Integer, Map<Integer, String>> merged) {
        List<PartsSnapshot> snapshots = new ArrayList<>();
        String fileName = file.getFileName().toString();
        for (int r = headerRow + 1; r <= sheet.getLastRowNum(); r++) {
            Row row = sheet.getRow(r);
            if (row == null) {
                continue;
            }
            String sku = text(row, col(cols, "sku"), merged);
            String location = text(row, col(cols, "location"), merged);
            String assetNo = text(row, col(cols, "assetNo"), merged);
            if (sku.isBlank() && location.isBlank() && assetNo.isBlank()) {
                continue;
            }
            SourceRef anchor = new SourceRef(fileName, sheet.getSheetName(), r + 1, "备件料号", sku);
            snapshots.add(new PartsSnapshot(
                    text(row, col(cols, "woNo"), merged),
                    assetNo,
                    text(row, col(cols, "model"), merged),
                    text(row, col(cols, "suffix"), merged),
                    text(row, col(cols, "serialNo"), merged),
                    sku,
                    intValue(row, col(cols, "onHand"), merged),
                    intValue(row, col(cols, "reserved"), merged),
                    text(row, col(cols, "inTransitEta"), merged),
                    location,
                    text(row, col(cols, "warrantyFrom"), merged),
                    text(row, col(cols, "warrantyTo"), merged),
                    text(row, col(cols, "vendor"), merged),
                    text(row, col(cols, "contractNo"), merged),
                    anchor));
        }
        return snapshots;
    }

    private int col(Map<String, Integer> cols, String field) {
        Integer idx = cols.get(field);
        return idx == null ? -1 : idx;
    }

    /** 读原值，不截断、不补零；空单元格返回空串。 */
    private String text(Row row, int col, Map<Integer, Map<Integer, String>> merged) {
        if (col < 0) {
            return "";
        }
        Map<Integer, String> byRow = merged.get(col);
        if (byRow != null && byRow.containsKey(row.getRowNum())) {
            return byRow.get(row.getRowNum());
        }
        Cell cell = row.getCell(col);
        if (cell == null) {
            return "";
        }
        return formatter.formatCellValue(cell);
    }

    /** 数值列：空单元格是「没有这个值」，与 0 不同。 */
    private Integer intValue(Row row, int col, Map<Integer, Map<Integer, String>> merged) {
        if (col < 0) {
            return null;
        }
        Map<Integer, String> byRow = merged.get(col);
        if (byRow != null && byRow.containsKey(row.getRowNum())) {
            return parseInt(byRow.get(row.getRowNum()));
        }
        Cell cell = row.getCell(col);
        if (cell == null) {
            return null;
        }
        CellType type = cell.getCellType() == CellType.FORMULA ? cell.getCachedFormulaResultType() : cell.getCellType();
        if (type == CellType.NUMERIC) {
            return (int) cell.getNumericCellValue();
        }
        if (type == CellType.STRING) {
            return parseInt(cell.getStringCellValue());
        }
        return null;
    }

    private Integer parseInt(String raw) {
        if (raw == null) {
            return null;
        }
        String t = raw.trim();
        if (t.isEmpty()) {
            return null;
        }
        try {
            return Integer.valueOf(t);
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private String normalizeHeader(String raw) {
        String v = TextNormalizer.normalize(raw);
        return v == null ? "" : v.toLowerCase();
    }

    private String headerLabel(String field) {
        return headerAliases.getOrDefault(field, List.of(field)).get(0);
    }

    // ------------------------------------------------------------------
    // CSV 形态（inbox/wo/*.csv）：单行表头 + 别名映射，编码自动探测。
    // ------------------------------------------------------------------

    private List<PartsSnapshot> readCsv(Path file) {
        byte[] raw;
        try {
            raw = Files.readAllBytes(file);
        } catch (IOException e) {
            throw HttpProblem.of(ProblemSlugs.SOURCE_CORRUPT, "CSV 读不了",
                    e.getMessage(), "请确认文件没有损坏、没有被其他程序独占锁定");
        }
        if (raw.length == 0) {
            throw HttpProblem.of(ProblemSlugs.SOURCE_EMPTY, "CSV 文件为空",
                    file.toString(), "请让库管重新导出");
        }
        Charset charset = detectEncoding(raw);
        String text = new String(raw, charset);
        if (!text.isEmpty() && text.charAt(0) == '\uFEFF') {
            text = text.substring(1); // 去 BOM
        }
        List<List<String>> rows = parseCsv(text);
        if (rows.isEmpty()) {
            throw HttpProblem.of(ProblemSlugs.SOURCE_EMPTY, "CSV 文件为空",
                    file.toString(), "请让库管重新导出");
        }
        // 表头行 = 前 HEADER_SEARCH_DEPTH 行里含任一必需字段别名的行。
        int headerIdx = -1;
        for (int r = 0; r < Math.min(rows.size(), HEADER_SEARCH_DEPTH); r++) {
            for (String cell : rows.get(r)) {
                if (isHeaderAlias(normalizeHeader(cell))) {
                    headerIdx = r;
                    break;
                }
            }
            if (headerIdx >= 0) {
                break;
            }
        }
        if (headerIdx < 0) {
            throw HttpProblem.of(ProblemSlugs.FILE_HEADER_NOT_FOUND, "认不出表头",
                    "CSV 前 " + HEADER_SEARCH_DEPTH + " 行里没找到任何已知字段列",
                    "请确认这是备件库存导出表，不是别的表");
        }
        Map<String, Integer> cols = new HashMap<>();
        List<String> header = rows.get(headerIdx);
        for (int c = 0; c < header.size(); c++) {
            String text2 = normalizeHeader(header.get(c));
            if (text2.isEmpty()) {
                continue;
            }
            for (Map.Entry<String, List<String>> e : headerAliases.entrySet()) {
                if (e.getValue().contains(text2)) {
                    cols.putIfAbsent(e.getKey(), c);
                    break;
                }
            }
        }
        requireColumns(cols);

        String fileName = file.getFileName().toString();
        List<PartsSnapshot> snapshots = new ArrayList<>();
        for (int r = headerIdx + 1; r < rows.size(); r++) {
            List<String> row = rows.get(r);
            String sku = cell(row, cols, "sku");
            String location = cell(row, cols, "location");
            String assetNo = cell(row, cols, "assetNo");
            if (sku.isBlank() && location.isBlank() && assetNo.isBlank()) {
                continue;
            }
            SourceRef anchor = new SourceRef(fileName, null, r + 1, "备件料号", sku);
            snapshots.add(new PartsSnapshot(
                    cell(row, cols, "woNo"), assetNo, cell(row, cols, "model"),
                    cell(row, cols, "suffix"), cell(row, cols, "serialNo"), sku,
                    intCell(row, cols, "onHand"), intCell(row, cols, "reserved"),
                    cell(row, cols, "inTransitEta"), location,
                    cell(row, cols, "warrantyFrom"), cell(row, cols, "warrantyTo"),
                    cell(row, cols, "vendor"), cell(row, cols, "contractNo"), anchor));
        }
        return snapshots;
    }

    private String cell(List<String> row, Map<String, Integer> cols, String field) {
        Integer c = cols.get(field);
        if (c == null || c >= row.size()) {
            return "";
        }
        String v = row.get(c);
        return v == null ? "" : v.trim();
    }

    private Integer intCell(List<String> row, Map<String, Integer> cols, String field) {
        return parseInt(cell(row, cols, field));
    }

    /** 编码探测：强制指定优先；BOM → UTF-8；严格 UTF-8 解码失败 → GB18030。 */
    Charset detectEncoding(byte[] raw) {
        if (forcedEncoding != null && !forcedEncoding.isBlank()) {
            return Charset.forName(forcedEncoding.trim());
        }
        if (raw.length >= 3 && (raw[0] & 0xff) == 0xEF
                && (raw[1] & 0xff) == 0xBB && (raw[2] & 0xff) == 0xBF) {
            return StandardCharsets.UTF_8;
        }
        CharsetDecoder decoder = StandardCharsets.UTF_8.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT);
        try {
            decoder.decode(ByteBuffer.wrap(raw));
            return StandardCharsets.UTF_8;
        } catch (CharacterCodingException e) {
            return Charset.forName("GB18030");
        }
    }

    /** 最小 RFC4180 解析：支持双引号包裹与转义引号（""），不处理换行内引号外的怪异内容。 */
    static List<List<String>> parseCsv(String text) {
        List<List<String>> rows = new ArrayList<>();
        List<String> row = new ArrayList<>();
        StringBuilder field = new StringBuilder();
        boolean inQuotes = false;
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (inQuotes) {
                if (c == '"') {
                    if (i + 1 < text.length() && text.charAt(i + 1) == '"') {
                        field.append('"');
                        i++;
                    } else {
                        inQuotes = false;
                    }
                } else {
                    field.append(c);
                }
            } else if (c == '"') {
                inQuotes = true;
            } else if (c == ',') {
                row.add(field.toString());
                field.setLength(0);
            } else if (c == '\r') {
                // 跳过，\n 收尾
            } else if (c == '\n') {
                row.add(field.toString());
                field.setLength(0);
                rows.add(row);
                row = new ArrayList<>();
            } else {
                field.append(c);
            }
        }
        if (field.length() > 0 || !row.isEmpty()) {
            row.add(field.toString());
            rows.add(row);
        }
        return rows;
    }
}
