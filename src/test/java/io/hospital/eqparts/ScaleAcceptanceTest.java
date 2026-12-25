package io.hospital.eqparts;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.hospital.eqparts.adapters.FileDeliveryAdapter;
import io.hospital.eqparts.binding.BindingEngine;
import io.hospital.eqparts.domain.Conclusion;
import io.hospital.eqparts.domain.DemandRequest;
import io.hospital.eqparts.domain.PartsSnapshot;
import io.hospital.eqparts.fixtures.StressSnapshotWriter;
import org.apache.poi.ss.usermodel.Row;
import org.apache.poi.ss.usermodel.Sheet;
import org.apache.poi.ss.usermodel.Workbook;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 规模验收（Task 13）：数百条 PartsSnapshot（tests/stress/ 压力集）的
 * 正确性（与生成期望逐字段比对，文件投递路 round-trip 全等）与耗时，
 * 打印实际条数与秒数。
 *
 * <p>数据纪律：压力集是生成数据，本测试只验「搬运不丢字段、判定不崩、出处不丢、
 * 速度可接受」，**不做任何准确率声明**（准确率以 tests/gold/ 人工标注为准）。
 */
class ScaleAcceptanceTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private static final String[] HEADERS = {
            "工单号", "资产编号", "机型", "后缀", "序列号", "备件料号",
            "在库量", "已占用", "在途到货", "库位", "保修起", "保修止", "承保厂商", "合同号"};
    private static final String[] FIELDS = {
            "woNo", "assetNo", "model", "suffix", "serialNo", "sku",
            "onHand", "reserved", "inTransitEta", "location",
            "warrantyFrom", "warrantyTo", "vendor", "contractNo"};

    @TempDir
    Path tmp;

    @Test
    @DisplayName("规模验收：300+ 条 stress 行 round-trip 逐字段全等 + 判定耗时打印「N 条 / M 秒」")
    void scaleAcceptance() throws Exception {
        // 1) 生成压力集（确定性，与 GoldFixturesTest 同口径）。
        Map<String, Object> manifest = StressSnapshotWriter.writeDefault();
        int generated = (int) manifest.get("count");
        List<Map<String, Object>> rows = MAPPER.readValue(
                Files.readString(Path.of("tests/stress", StressSnapshotWriter.DATA_FILE),
                        StandardCharsets.UTF_8),
                new TypeReference<List<Map<String, Object>>>() {
                });
        assertEquals(generated, rows.size());
        assertTrue(rows.size() >= 300, "压力集应 ≥ 300 条，实际 " + rows.size());

        // 2) 写成真实形态 xlsx（件号按文本读，防前导零二次丢失；空值留空格）。
        Path xlsx = tmp.resolve("stress-scale.xlsx");
        long t0 = System.nanoTime();
        try (Workbook wb = new XSSFWorkbook(); OutputStream os = Files.newOutputStream(xlsx)) {
            Sheet sheet = wb.createSheet("备件库存");
            Row header = sheet.createRow(0);
            for (int i = 0; i < HEADERS.length; i++) {
                header.createCell(i).setCellValue(HEADERS[i]);
            }
            int r = 1;
            for (Map<String, Object> row : rows) {
                Row out = sheet.createRow(r++);
                for (int c = 0; c < FIELDS.length; c++) {
                    Object v = row.get(FIELDS[c]);
                    if (v == null) {
                        continue; // 空单元格 = 源头没有这个值
                    }
                    if ("onHand".equals(FIELDS[c]) || "reserved".equals(FIELDS[c])) {
                        out.createCell(c).setCellValue(((Number) v).doubleValue());
                    } else {
                        out.createCell(c).setCellValue(String.valueOf(v)); // 文本，保前导零
                    }
                }
            }
            wb.write(os);
        }
        long writeMs = (System.nanoTime() - t0) / 1_000_000;

        // 3) 读回 + 逐字段比对（null ≡ 空串；件号文本原样）。
        long t1 = System.nanoTime();
        List<PartsSnapshot> read = new FileDeliveryAdapter().read(xlsx);
        long readMs = (System.nanoTime() - t1) / 1_000_000;
        assertEquals(rows.size(), read.size(), "round-trip 条数必须一致");

        int mismatched = 0;
        for (int i = 0; i < rows.size(); i++) {
            Map<String, Object> expected = rows.get(i);
            PartsSnapshot actual = read.get(i);
            for (String field : FIELDS) {
                Object exp = expected.get(field);
                Object act = switch (field) {
                    case "onHand", "reserved" -> {
                        Integer n = switch (field) {
                            case "onHand" -> actual.onHand();
                            default -> actual.reserved();
                        };
                        yield n == null ? null : n;
                    }
                    case "woNo" -> actual.woNo();
                    case "assetNo" -> actual.assetNo();
                    case "model" -> actual.model();
                    case "suffix" -> actual.suffix();
                    case "serialNo" -> actual.serialNo();
                    case "sku" -> actual.sku();
                    case "inTransitEta" -> actual.inTransitEta();
                    case "location" -> actual.location();
                    case "warrantyFrom" -> actual.warrantyFrom();
                    case "warrantyTo" -> actual.warrantyTo();
                    case "vendor" -> actual.vendor();
                    case "contractNo" -> actual.contractNo();
                    default -> throw new IllegalStateException(field);
                };
                boolean equal = exp == null
                        ? (act == null || String.valueOf(act).isEmpty())
                        : ("onHand".equals(field) || "reserved".equals(field)
                                ? String.valueOf(exp).equals(String.valueOf(act))
                                : String.valueOf(exp).equals(act == null ? "" : String.valueOf(act)));
                if (!equal) {
                    mismatched++;
                    if (mismatched <= 3) {
                        System.err.println("[scale] 字段不一致 行" + i + " " + field
                                + " expected=" + exp + " actual=" + act);
                    }
                }
            }
        }
        assertEquals(0, mismatched, "逐字段比对必须全等");

        // 4) 判定耗时：每行造一个需求，全量压力集上跑判定内核。
        long t2 = System.nanoTime();
        int conclusions = 0;
        int withEvidence = 0;
        for (Map<String, Object> row : rows) {
            DemandRequest request = new DemandRequest(
                    String.valueOf(row.get("woNo")), String.valueOf(row.get("assetNo")),
                    String.valueOf(row.get("serialNo")), String.valueOf(row.get("model")),
                    String.valueOf(row.get("suffix")), "2026-11-01",
                    List.of(new DemandRequest.DemandItem(String.valueOf(row.get("sku")), 1)));
            List<Conclusion> out = new BindingEngine("scale-test").evaluate(request, read);
            assertNotNull(out.get(0));
            conclusions++;
            if (!out.get(0).evidenceRefs().isEmpty()) {
                withEvidence++;
            }
        }
        long judgeMs = (System.nanoTime() - t2) / 1_000_000;

        System.out.println("[scale] " + rows.size() + " 条 / 写 xlsx " + writeMs + " ms"
                + " / 读回 " + readMs + " ms / 判定 " + judgeMs + " ms"
                + "（" + conclusions + " 条结论，" + withEvidence + " 条带出处）");
        final int conclusionCount = conclusions;
        final int evidenceCount = withEvidence;
        assertAll(
                () -> assertEquals(conclusionCount, rows.size()),
                () -> assertEquals(conclusionCount, evidenceCount, "每条结论都必须带出处"),
                () -> assertTrue(judgeMs < 30_000, "判定耗时应在可接受范围：" + judgeMs + " ms"));
    }
}