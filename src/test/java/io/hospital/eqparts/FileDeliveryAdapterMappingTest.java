package io.hospital.eqparts;

import io.hospital.eqparts.adapters.FileDeliveryAdapter;
import io.hospital.eqparts.adapters.HttpProblem;
import io.hospital.eqparts.adapters.ProblemSlugs;
import io.hospital.eqparts.domain.PartsSnapshot;
import org.apache.poi.ss.usermodel.Row;
import org.apache.poi.ss.usermodel.Sheet;
import org.apache.poi.ss.usermodel.Workbook;
import org.apache.poi.ss.util.CellRangeAddress;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.OutputStream;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 文件投递形态深化验收（Task 34，adapters v2）：六类边界用例各有独立测试——
 * 两行表头 / 合并单元格 / 列改名（映射表配置化）/ GB18030 生僻字 /
 * 缺列点名 / 损坏文件；另加多出无关列忽略与列顺序变化容错。
 */
class FileDeliveryAdapterMappingTest {

    private static final List<String> STANDARD_HEADERS = List.of(
            "工单号", "资产编号", "机型", "后缀", "序列号", "备件料号", "在库量", "已占用", "库位");

    private static List<List<String>> dataRows() {
        return List.of(
                List.of("WO-1", "EQ-1", "BS-200", "A", "SN-1", "0088005", "2", "1", "城东库·A区"),
                List.of("WO-1", "EQ-1", "BS-200", "A", "SN-1", "0088006", "1", "0", "城东库·A区"),
                List.of("WO-2", "EQ-2", "XS-800", "B", "SN-2", "0077001", "3", "1", "城南库·B区"));
    }

    /** 写一个 xlsx：rows 第 0 行起；merges 为 [firstRow,lastRow,firstCol,lastCol]。 */
    private static Path writeXlsx(Path dir, String name, List<List<String>> rows,
                                  List<int[]> merges) throws Exception {
        Files.createDirectories(dir);
        Path file = dir.resolve(name);
        try (Workbook wb = new XSSFWorkbook()) {
            Sheet sheet = wb.createSheet("备件库存");
            for (int r = 0; r < rows.size(); r++) {
                Row row = sheet.createRow(r);
                List<String> cells = rows.get(r);
                for (int c = 0; c < cells.size(); c++) {
                    row.createCell(c).setCellValue(cells.get(c));
                }
            }
            if (merges != null) {
                for (int[] m : merges) {
                    sheet.addMergedRegion(new CellRangeAddress(m[0], m[1], m[2], m[3]));
                }
            }
            try (OutputStream os = Files.newOutputStream(file)) {
                wb.write(os);
            }
        }
        return file;
    }

    @Test
    @DisplayName("边界 1/6 两行表头：区段标题行 + 字段名行 → 解析出正确条数与字段")
    void twoRowHeaderParsesCorrectCount() throws Exception {
        List<List<String>> rows = new java.util.ArrayList<>();
        // 第 0 行：合并的区段标题（设备信息 / 库存信息）。
        rows.add(List.of("设备信息", "", "", "库存信息", "", ""));
        rows.add(STANDARD_HEADERS);
        rows.addAll(dataRows());
        Path file = writeXlsx(Path.of("target/test-fixture/task34"), "two-row-header.xlsx",
                rows, List.of(new int[]{0, 0, 0, 2}, new int[]{0, 0, 3, 5}));

        List<PartsSnapshot> snapshots = new FileDeliveryAdapter().read(file);
        assertAll(
                () -> assertEquals(3, snapshots.size(), "两行表头样例解析出正确条数"),
                () -> assertEquals("0088005", snapshots.get(0).sku()),
                () -> assertEquals(2, snapshots.get(0).onHand()),
                () -> assertEquals("城南库·B区", snapshots.get(2).location()));
    }

    @Test
    @DisplayName("边界 2/6 合并单元格：同一台机器多料号共用一段 → 每行都拿到合并值")
    void mergedCellsFillEveryRow() throws Exception {
        List<List<String>> rows = new java.util.ArrayList<>();
        rows.add(STANDARD_HEADERS);
        // 数据行：EQ-1 的资产编号/序列号/机型/后缀合并跨 3 行（值只写在左上角）。
        rows.add(List.of("WO-1", "EQ-1", "BS-200", "A", "SN-1", "0088005", "2", "1", "城东库·A区"));
        rows.add(List.of("WO-1", "", "", "", "", "0088006", "1", "0", "城东库·A区"));
        rows.add(List.of("WO-1", "", "", "", "", "0088007", "0", "0", "城东库·A区"));
        // 合并区：第 1-3 行（0 基）的第 1/2/3/4 列（资产编号/机型/后缀/序列号）。
        Path file = writeXlsx(Path.of("target/test-fixture/task34"), "merged.xlsx",
                rows, List.of(
                        new int[]{1, 3, 1, 1},   // 资产编号
                        new int[]{1, 3, 2, 2},   // 机型
                        new int[]{1, 3, 3, 3},   // 后缀
                        new int[]{1, 3, 4, 4})); // 序列号

        List<PartsSnapshot> snapshots = new FileDeliveryAdapter().read(file);
        assertAll(
                () -> assertEquals(3, snapshots.size()),
                () -> assertEquals("EQ-1", snapshots.get(1).assetNo(), "合并值落到每一行"),
                () -> assertEquals("SN-1", snapshots.get(2).serialNo()),
                () -> assertEquals("BS-200", snapshots.get(1).model()),
                () -> assertEquals("0088006", snapshots.get(1).sku()),
                () -> assertEquals(0, snapshots.get(2).onHand(), "在库 0 与缺失不同"));
    }

    @Test
    @DisplayName("边界 3/6 列改名：映射表配置化——有配置认得改名列，无配置点名缺列")
    void renamedColumnsUseConfigurableMapping() throws Exception {
        Path dir = Path.of("target/test-fixture/task34");
        // 改名列：备件料号→部件编号、在库量→库存数、库位→存放位置。
        List<List<String>> renamed = List.of(
                List.of("工单号", "资产编号", "机型", "后缀", "序列号", "部件编号", "库存数", "已占用", "存放位置"),
                List.of("WO-1", "EQ-1", "BS-200", "A", "SN-1", "0088005", "2", "1", "城东库·A区"));
        Path file = writeXlsx(dir, "renamed.xlsx", renamed, null);

        // 3a 别名→字段名写法。
        Path mapping1 = dir.resolve("mapping-alias.json");
        Files.writeString(mapping1, """
                {"部件编号": "sku", "库存数": "onHand", "存放位置": "location"}
                """, StandardCharsets.UTF_8);
        List<PartsSnapshot> withConfig =
                new FileDeliveryAdapter(null, mapping1.toString()).read(file);
        assertAll(
                () -> assertEquals(1, withConfig.size()),
                () -> assertEquals("0088005", withConfig.get(0).sku()),
                () -> assertEquals(2, withConfig.get(0).onHand()),
                () -> assertEquals("城东库·A区", withConfig.get(0).location()));

        // 3b 字段名→别名数组写法。
        Path mapping2 = dir.resolve("mapping-field.json");
        Files.writeString(mapping2, """
                {"sku": ["部件编号"], "onHand": ["库存数"], "location": ["存放位置"]}
                """, StandardCharsets.UTF_8);
        List<PartsSnapshot> withConfig2 =
                new FileDeliveryAdapter(null, mapping2.toString()).read(file);
        assertEquals("0088005", withConfig2.get(0).sku());

        // 3c 无配置：改名列认不出 → 缺列拒判并点名（备件料号/在库量/库位）。
        HttpProblem problem = assertThrows(HttpProblem.class,
                () -> new FileDeliveryAdapter().read(file));
        assertAll(
                () -> assertEquals(ProblemSlugs.SOURCE_MISSING_COLUMN, problem.problemSlug()),
                () -> assertTrue(problem.detail().contains("备件料号"), problem.detail()),
                () -> assertTrue(problem.detail().contains("在库量"), problem.detail()),
                () -> assertTrue(problem.detail().contains("库位"), problem.detail()));
    }

    @Test
    @DisplayName("边界 4/6 GB18030：生僻字货位名原样保真（自动探测）")
    void gb18030RareCharactersPreserved() throws Exception {
        Path dir = Path.of("target/test-fixture/task34");
        String csv = String.join("\n",
                String.join(",", STANDARD_HEADERS),
                "WO-1,EQ-1,BS-200,A,SN-1,0088005,2,1,城东库·龘区·靐号架") + "\n";
        Path file = dir.resolve("gb18030.csv");
        Files.write(file, csv.getBytes(Charset.forName("GB18030")));

        List<PartsSnapshot> snapshots = new FileDeliveryAdapter().read(file);
        assertAll(
                () -> assertEquals(1, snapshots.size()),
                () -> assertEquals("城东库·龘区·靐号架", snapshots.get(0).location(),
                        "GB18030 生僻字货位原样保真"),
                () -> assertEquals("0088005", snapshots.get(0).sku()));
    }

    @Test
    @DisplayName("边界 5/6 缺列：拒判并点名缺哪列（序列号），不静默跳过")
    void missingColumnNamesTheGap() throws Exception {
        List<List<String>> rows = new java.util.ArrayList<>();
        rows.add(List.of("工单号", "资产编号", "机型", "后缀", "备件料号", "在库量", "已占用", "库位"));
        rows.add(List.of("WO-1", "EQ-1", "BS-200", "A", "0088005", "2", "1", "城东库"));
        Path file = writeXlsx(Path.of("target/test-fixture/task34"), "missing-serial.xlsx",
                rows, null);

        HttpProblem problem = assertThrows(HttpProblem.class,
                () -> new FileDeliveryAdapter().read(file));
        assertAll(
                () -> assertEquals(ProblemSlugs.SOURCE_MISSING_COLUMN, problem.problemSlug()),
                () -> assertTrue(problem.detail().contains("序列号"),
                        "要点名缺哪列：" + problem.detail()),
                () -> assertTrue(problem.hint().contains("列名映射"), problem.hint()));
    }

    @Test
    @DisplayName("边界 6/6 损坏文件：垃圾字节冒充 xlsx → source.corrupt 明确失败")
    void corruptFileFailsExplicitly() throws Exception {
        Path dir = Path.of("target/test-fixture/task34");
        Files.createDirectories(dir);
        Path file = dir.resolve("corrupt.xlsx");
        Files.write(file, "这不是 Excel，是扫描件占位的垃圾字节".getBytes(StandardCharsets.UTF_8));

        HttpProblem problem = assertThrows(HttpProblem.class,
                () -> new FileDeliveryAdapter().read(file));
        assertEquals(ProblemSlugs.SOURCE_CORRUPT, problem.problemSlug());
        assertFalse(problem.detail().isBlank());
    }

    @Test
    @DisplayName("模板残缺容错：多出无关列忽略不报错；列顺序变化照常解析")
    void extraColumnsIgnoredAndOrderChangesTolerated() throws Exception {
        Path dir = Path.of("target/test-fixture/task34");
        // 多出无关列（备注/打印时间）+ 列顺序打乱。
        List<List<String>> rows = List.of(
                List.of("打印时间", "备件料号", "备注", "工单号", "库位", "资产编号", "机型", "后缀",
                        "序列号", "在库量", "已占用"),
                List.of("2026-12-20 08:00", "0088005", "无关备注", "WO-1", "城东库·A区", "EQ-1",
                        "BS-200", "A", "SN-1", "2", "1"));
        Path file = writeXlsx(dir, "messy-order.xlsx", rows, null);

        List<PartsSnapshot> snapshots = new FileDeliveryAdapter().read(file);
        assertAll(
                () -> assertEquals(1, snapshots.size(), "无关列不报错"),
                () -> assertEquals("0088005", snapshots.get(0).sku()),
                () -> assertEquals("WO-1", snapshots.get(0).woNo()),
                () -> assertEquals("城东库·A区", snapshots.get(0).location()),
                () -> assertEquals(2, snapshots.get(0).onHand()),
                () -> assertEquals("SN-1", snapshots.get(0).serialNo()));
    }

    @Test
    @DisplayName("映射配置读不了 → 明确失败不静默回落；配置不存在 → source.not-found")
    void brokenMappingConfigFailsExplicitly() throws Exception {
        Path dir = Path.of("target/test-fixture/task34");
        Files.createDirectories(dir);
        Path badConfig = dir.resolve("bad-mapping.json");
        Files.writeString(badConfig, "{ 这不是合法 JSON", StandardCharsets.UTF_8);

        HttpProblem problem = assertThrows(HttpProblem.class,
                () -> FileDeliveryAdapter.loadAliases(badConfig.toString()));
        assertAll(
                () -> assertEquals(ProblemSlugs.SOURCE_CORRUPT, problem.problemSlug()),
                () -> assertTrue(problem.detail().contains("列名映射"), problem.detail()));

        HttpProblem notFound = assertThrows(HttpProblem.class,
                () -> FileDeliveryAdapter.loadAliases(dir.resolve("no-such-mapping.json").toString()));
        assertEquals(ProblemSlugs.SOURCE_NOT_FOUND, notFound.problemSlug());

        // 合法配置：内置别名保留 + 新别名合并。
        Path good = dir.resolve("good-mapping.json");
        Files.writeString(good, """
                {"sku": ["部件编号"]}
                """, StandardCharsets.UTF_8);
        var aliases = FileDeliveryAdapter.loadAliases(good.toString());
        assertAll(
                () -> assertTrue(aliases.get("sku").contains("备件料号"), "内置别名保留"),
                () -> assertTrue(aliases.get("sku").contains("部件编号"), "新别名合并"));
    }
}