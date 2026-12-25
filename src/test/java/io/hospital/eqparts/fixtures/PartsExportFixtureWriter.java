package io.hospital.eqparts.fixtures;

import org.apache.poi.ss.usermodel.Row;
import org.apache.poi.ss.usermodel.Sheet;
import org.apache.poi.ss.util.CellRangeAddress;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

/**
 * 真实形态样例生成器：写 tests/samples/ 下的备件导出与工单需求。
 *
 * <p>这份样例刻意带着院内导出的毛病：
 * <ul>
 *   <li>两行表头：第一行是合并的区段标题，第二行才是字段名；</li>
 *   <li>同一台机器的多个料号共用一段合并单元格（工单 / 资产 / 机型 / 后缀 / 序列号）；</li>
 *   <li>件号列有一行被 Excel 当成数字，前导零当场丢掉（0088001 → 88001）；</li>
 *   <li>有一行在库量是空的（表示「源头没维护」，不是 0）；</li>
 *   <li>有一行合同号超长（400 字），解析时不能截断；</li>
 *   <li>库位名里有生僻字（城东库·龘区·靐号架），且必须是 GB18030 能编码的字符。</li>
 * </ul>
 *
 * <p>重新生成：{@code mvn -q test-compile exec:exec -Dexec.classpathScope=test
 * -Dexec.mainClass=io.hospital.eqparts.fixtures.PartsExportFixtureWriter}
 */
public final class PartsExportFixtureWriter {

    public static final String EXPORT_FILE = "parts-export-001.xlsx";
    public static final String REQUEST_FILE = "wo-request-001.json";

    /** 生僻字库位名：GB18030 必须能编码，解析后必须逐字相同。 */
    public static final String RARE_LOCATION = "城东库·龘区·靐号架";

    /** 超长合同号：400 字，解析后必须逐字相同、不截断。 */
    public static final String LONG_CONTRACT_NO = "EXAMPLE-CT-2026-" + "9".repeat(380);

    public static void main(String[] args) throws IOException {
        Path dir = args.length > 0 ? Path.of(args[0]) : Path.of("tests/samples");
        write(dir);
        System.out.println("已写出样例：" + dir.resolve(EXPORT_FILE));
        System.out.println("已写出样例：" + dir.resolve(REQUEST_FILE));
    }

    /** 生成到指定目录（覆盖已有文件）。 */
    public static void write(Path dir) throws IOException {
        Files.createDirectories(dir);
        writeWorkbook(dir.resolve(EXPORT_FILE));
        Files.writeString(dir.resolve(REQUEST_FILE), requestJson(), StandardCharsets.UTF_8);
    }

    /** 只在缺失时补写，保证已入库的样例不被覆盖。 */
    public static void writeIfMissing(Path dir) throws IOException {
        Files.createDirectories(dir);
        if (!Files.exists(dir.resolve(EXPORT_FILE))) {
            writeWorkbook(dir.resolve(EXPORT_FILE));
        }
        if (!Files.exists(dir.resolve(REQUEST_FILE))) {
            Files.writeString(dir.resolve(REQUEST_FILE), requestJson(), StandardCharsets.UTF_8);
        }
    }

    private static void writeWorkbook(Path file) throws IOException {
        try (XSSFWorkbook wb = new XSSFWorkbook()) {
            Sheet sheet = wb.createSheet("备件库存");

            // 第一行：区段标题（横向合并）
            Row title = sheet.createRow(0);
            title.createCell(0).setCellValue("工单与设备");
            title.createCell(5).setCellValue("备件与库存");
            title.createCell(9).setCellValue("保修与合同");
            sheet.addMergedRegion(new CellRangeAddress(0, 0, 0, 4));
            sheet.addMergedRegion(new CellRangeAddress(0, 0, 5, 8));
            sheet.addMergedRegion(new CellRangeAddress(0, 0, 9, 13));

            // 第二行：字段名
            String[] headers = {"工单号", "资产编号", "机型", "后缀", "序列号",
                    "备件料号", "在库量", "已占用", "在途到货", "库位",
                    "保修起", "保修止", "承保厂商", "合同号"};
            Row head = sheet.createRow(1);
            for (int i = 0; i < headers.length; i++) {
                head.createCell(i).setCellValue(headers[i]);
            }

            // 工单一：WO-EXAMPLE-001 / EQ-EXAMPLE-001（4 个料号共用一段合并单元格）
            Row a1 = sheet.createRow(2);
            a1.createCell(0).setCellValue("WO-EXAMPLE-001");
            a1.createCell(1).setCellValue("EQ-EXAMPLE-001");
            a1.createCell(2).setCellValue("生化分析仪-720");
            a1.createCell(3).setCellValue("标准版");
            a1.createCell(4).setCellValue("SN-EXAMPLE-0001");
            a1.createCell(5).setCellValue(88001d);   // 0088001 被 Excel 当数字，前导零丢了
            a1.createCell(6).setCellValue(2d);
            a1.createCell(7).setCellValue(1d);
            a1.createCell(9).setCellValue("城东库·壹区");

            Row a2 = sheet.createRow(3);
            a2.createCell(5).setCellValue("0088002");
            // 在库量、已占用留空：表示源头没维护，不是 0
            a2.createCell(9).setCellValue("城东库·贰区");

            Row a3 = sheet.createRow(4);
            a3.createCell(5).setCellValue("0088005");
            a3.createCell(6).setCellValue(2d);
            a3.createCell(7).setCellValue(1d);
            a3.createCell(8).setCellValue("2026-12-05");
            a3.createCell(9).setCellValue(RARE_LOCATION);
            a3.createCell(10).setCellValue("2025-03-01");
            a3.createCell(11).setCellValue("2027-02-28");
            a3.createCell(12).setCellValue("示例厂商甲");
            a3.createCell(13).setCellValue("EXAMPLE-CT-0001");

            Row a4 = sheet.createRow(5);
            a4.createCell(5).setCellValue("0088003");
            a4.createCell(6).setCellValue(1d);
            a4.createCell(7).setCellValue(1d);
            a4.createCell(9).setCellValue("城东库·叁区");

            // 工单 / 资产 / 机型 / 后缀 / 序列号 各自纵向合并（同一台机器共用一段）
            for (int c = 0; c <= 4; c++) {
                sheet.addMergedRegion(new CellRangeAddress(2, 5, c, c));
            }

            // 工单二：另一台设备（资产编号与工单不符的拒判样本）
            Row b1 = sheet.createRow(6);
            b1.createCell(0).setCellValue("WO-EXAMPLE-002");
            b1.createCell(1).setCellValue("EQ-EXAMPLE-002");
            b1.createCell(2).setCellValue("生化分析仪-720");
            b1.createCell(3).setCellValue("增强版");
            b1.createCell(4).setCellValue("SN-EXAMPLE-0002");
            b1.createCell(5).setCellValue("0088010");
            b1.createCell(6).setCellValue(5d);
            b1.createCell(7).setCellValue(0d);
            b1.createCell(9).setCellValue("城南库·壹区");

            Row b2 = sheet.createRow(7);
            b2.createCell(5).setCellValue("0088011");
            b2.createCell(6).setCellValue(2d);
            b2.createCell(7).setCellValue(0d);
            b2.createCell(9).setCellValue("城南库·贰区");

            Row b3 = sheet.createRow(8);
            b3.createCell(5).setCellValue("0088012");
            b3.createCell(6).setCellValue(2d);
            b3.createCell(7).setCellValue(0d);
            b3.createCell(9).setCellValue("城南库·叁区");
            b3.createCell(13).setCellValue(LONG_CONTRACT_NO);

            for (int c = 0; c <= 4; c++) {
                sheet.addMergedRegion(new CellRangeAddress(6, 8, c, c));
            }

            try (OutputStream out = Files.newOutputStream(file)) {
                wb.write(out);
            }
        }
    }

    private static String requestJson() {
        return """
                {
                  "woNo": "WO-EXAMPLE-001",
                  "assetNo": "EQ-EXAMPLE-001",
                  "serialNo": "SN-EXAMPLE-0001",
                  "model": "生化分析仪-720",
                  "suffix": "标准版",
                  "faultDate": "2026-11-20",
                  "items": [
                    { "sku": "0088001", "qty": 1 },
                    { "sku": "0088002", "qty": 1 },
                    { "sku": "0088003", "qty": 1 },
                    { "sku": "0088005", "qty": 1 },
                    { "sku": "0088010", "qty": 1 },
                    { "sku": "0088011", "qty": 1 },
                    { "sku": "0088012", "qty": 1 }
                  ]
                }
                """;
    }
}
