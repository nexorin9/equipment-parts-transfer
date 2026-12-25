package io.hospital.eqparts;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import io.hospital.eqparts.adapters.DbViewAdapter;
import io.hospital.eqparts.adapters.FileDeliveryAdapter;
import io.hospital.eqparts.adapters.HttpInterfaceAdapter;
import io.hospital.eqparts.adapters.HttpProblem;
import io.hospital.eqparts.adapters.ProblemSlugs;
import io.hospital.eqparts.domain.PartsSnapshot;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.Statement;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 取数适配层一致性验收（Task 7，CLAUDE.md Phase 4 硬约束 3）：
 * 同一份样例数据走 file / http / db 三条路，产出的 PartsSnapshot 逐字段相等；
 * 同一失败场景（缺列）在三路得到同一 problemSlug。
 *
 * <p>空值口径：null 与空串都表示「源头没有这个值」（TextNormalizer.sameValue 口径），
 * 比对时视为相等。
 */
class AdapterConformanceTest {

    private static final String WO_NO = "WO-EXAMPLE-001";
    private static final String ASSET_NO = "EQ-EXAMPLE-001";
    private static final String MODEL = "BS-200";
    private static final String SUFFIX = "A";
    private static final String SERIAL_NO = "SN-EXAMPLE-001";
    private static final String SKU = "0088005";
    private static final int ON_HAND = 2;
    private static final int RESERVED = 1;
    private static final String ETA = "";
    private static final String LOCATION = "城东库·A区·1号架";
    private static final String W_FROM = "2026-01-01";
    private static final String W_TO = "2026-12-31";
    private static final String VENDOR = "示例医疗";
    private static final String CONTRACT = "HT-EXAMPLE-001";
    private static final String WAREHOUSE = "W1";

    private static HttpServer httpServer;
    private static String httpBase;
    private static Path dbFile;
    private static Path xlsxFile;
    private static Path csvFile;
    private static final AtomicReference<String> lastAuthHeader = new AtomicReference<>();
    private static final List<String> allAuthHeaders =
            java.util.Collections.synchronizedList(new java.util.ArrayList<>());

    @BeforeAll
    static void setUpSources() throws Exception {
        // --- 文件形态：xlsx（POI 生成，标准两行表头里的第二行字段名） ---
        xlsxFile = Files.createTempFile("conformance-", ".xlsx");
        writeConformanceXlsx(xlsxFile);
        csvFile = Files.createTempFile("conformance-", ".csv");
        Files.writeString(csvFile, conformanceCsv(), StandardCharsets.UTF_8);

        // --- 接口形态：本地 HTTP 服务（测试层替身，真实协议 = OpenAI 之外的院内 REST） ---
        httpServer = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        httpServer.createContext("/api/v1/assets/", exchange -> {
            lastAuthHeader.set(exchange.getRequestHeaders().getFirst("Authorization"));
            allAuthHeaders.add(lastAuthHeader.get());
            String path = exchange.getRequestURI().getPath();
            if (!path.endsWith("/" + ASSET_NO)) {
                respond(exchange, 404, "{\"error\":\"not found\"}");
                return;
            }
            respond(exchange, 200, """
                    {"assetNo":"%s","model":"%s","suffix":"%s","serialNo":"%s",
                     "warrantyFrom":"%s","warrantyTo":"%s","vendor":"%s","contractNo":"%s",
                     "location":"%s","responsibleEngineer":"张工"}
                    """.formatted(ASSET_NO, MODEL, SUFFIX, SERIAL_NO, W_FROM, W_TO, VENDOR, CONTRACT, LOCATION));
        });
        httpServer.createContext("/api/v1/parts", exchange -> {
            lastAuthHeader.set(exchange.getRequestHeaders().getFirst("Authorization"));
            allAuthHeaders.add(lastAuthHeader.get());
            String query = exchange.getRequestURI().getQuery();
            if (query == null || !query.contains("sku=" + SKU)) {
                respond(exchange, 200, "[]");
                return;
            }
            respond(exchange, 200, """
                    [{"sku":"%s","onHand":%d,"reserved":%d,"inTransitEta":"%s",
                      "location":"%s","warehouseId":"%s"}]
                    """.formatted(SKU, ON_HAND, RESERVED, ETA, LOCATION, WAREHOUSE));
        });
        httpServer.start();
        httpBase = "http://127.0.0.1:" + httpServer.getAddress().getPort();

        // --- 库视图形态：SQLite 双视图（测试层替身；真实部署为院内只读账号 + 视图） ---
        dbFile = Files.createTempFile("conformance-", ".sqlite");
        try (Connection conn = DriverManager.getConnection("jdbc:sqlite:" + dbFile);
             Statement st = conn.createStatement()) {
            st.execute("""
                    CREATE TABLE EQUIPMENT_LEDGER (
                        ASSET_NO TEXT, MODEL TEXT, SUFFIX TEXT, SERIAL_NO TEXT,
                        WARRANTY_FROM TEXT, WARRANTY_TO TEXT, VENDOR TEXT,
                        CONTRACT_NO TEXT, LOCATION TEXT)
                    """);
            st.execute("""
                    CREATE TABLE STOCK_OCCUPANCY (
                        SKU TEXT, ON_HAND INTEGER, RESERVED INTEGER,
                        IN_TRANSIT_ETA TEXT, LOCATION TEXT, WAREHOUSE_ID TEXT)
                    """);
            st.execute("INSERT INTO EQUIPMENT_LEDGER VALUES ('%s','%s','%s','%s','%s','%s','%s','%s','%s')"
                    .formatted(ASSET_NO, MODEL, SUFFIX, SERIAL_NO, W_FROM, W_TO, VENDOR, CONTRACT, LOCATION));
            st.execute("INSERT INTO STOCK_OCCUPANCY VALUES ('%s',%d,%d,'%s','%s','%s')"
                    .formatted(SKU, ON_HAND, RESERVED, ETA, LOCATION, WAREHOUSE));
        }
    }

    @AfterAll
    static void tearDown() {
        if (httpServer != null) {
            httpServer.stop(0);
        }
    }

    private static void respond(com.sun.net.httpserver.HttpExchange exchange, int code, String body)
            throws java.io.IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", "application/json; charset=utf-8");
        exchange.sendResponseHeaders(code, bytes.length);
        try (OutputStream os = exchange.getResponseBody()) {
            os.write(bytes);
        }
    }

    private static void writeConformanceXlsx(Path file) throws Exception {
        try (org.apache.poi.ss.usermodel.Workbook wb = new org.apache.poi.xssf.usermodel.XSSFWorkbook()) {
            org.apache.poi.ss.usermodel.Sheet sheet = wb.createSheet("备件库存");
            String[] header = {"工单号", "资产编号", "机型", "后缀", "序列号", "备件料号",
                    "在库量", "已占用", "在途到货", "库位", "保修起", "保修止", "承保厂商", "合同号"};
            org.apache.poi.ss.usermodel.Row h = sheet.createRow(0);
            for (int i = 0; i < header.length; i++) {
                h.createCell(i).setCellValue(header[i]);
            }
            org.apache.poi.ss.usermodel.Row r = sheet.createRow(1);
            r.createCell(0).setCellValue(WO_NO);
            r.createCell(1).setCellValue(ASSET_NO);
            r.createCell(2).setCellValue(MODEL);
            r.createCell(3).setCellValue(SUFFIX);
            r.createCell(4).setCellValue(SERIAL_NO);
            r.createCell(5).setCellValue(SKU);
            r.createCell(6).setCellValue(ON_HAND);
            r.createCell(7).setCellValue(RESERVED);
            r.createCell(8).setCellValue(ETA);
            r.createCell(9).setCellValue(LOCATION);
            r.createCell(10).setCellValue(W_FROM);
            r.createCell(11).setCellValue(W_TO);
            r.createCell(12).setCellValue(VENDOR);
            r.createCell(13).setCellValue(CONTRACT);
            try (java.io.OutputStream os = Files.newOutputStream(file)) {
                wb.write(os);
            }
        }
    }

    private static String conformanceCsv() {
        return String.join(",", "工单号", "资产编号", "机型", "后缀", "序列号", "备件料号",
                "在库量", "已占用", "在途到货", "库位", "保修起", "保修止", "承保厂商", "合同号") + "\n"
                + String.join(",", WO_NO, ASSET_NO, MODEL, SUFFIX, SERIAL_NO, SKU,
                String.valueOf(ON_HAND), String.valueOf(RESERVED), ETA, LOCATION,
                W_FROM, W_TO, VENDOR, CONTRACT) + "\n";
    }

    private static PartsSnapshot fromFile(Path file) {
        List<PartsSnapshot> rows = new FileDeliveryAdapter().read(file);
        assertEquals(1, rows.size(), "样例应只有一行：" + file);
        return rows.get(0);
    }

    private static PartsSnapshot fromHttp() {
        HttpInterfaceAdapter.HttpConfig config = new HttpInterfaceAdapter.HttpConfig(
                httpBase, httpBase, "test-token-eq", "test-token-parts", 5000);
        return new HttpInterfaceAdapter(config).fetchSnapshot(WO_NO, ASSET_NO, SKU, WAREHOUSE);
    }

    private static PartsSnapshot fromDb() {
        DbViewAdapter.DbConfig config = new DbViewAdapter.DbConfig(
                "jdbc:sqlite:" + dbFile, null, null,
                "jdbc:sqlite:" + dbFile, null, null,
                "EQUIPMENT_LEDGER", "STOCK_OCCUPANCY", 5000);
        return new DbViewAdapter(config).fetchSnapshot(WO_NO, ASSET_NO, SKU, WAREHOUSE);
    }

    /** null 与空串都算「没有值」，其余逐字段相等。 */
    private static String norm(String s) {
        return s == null ? "" : s;
    }

    @Test
    @DisplayName("同一份样例走 file / http / db 三条路，PartsSnapshot 逐字段相等")
    void threeAdaptersProduceEqualSnapshots() {
        PartsSnapshot viaXlsx = fromFile(xlsxFile);
        PartsSnapshot viaCsv = fromFile(csvFile);
        PartsSnapshot viaHttp = fromHttp();
        PartsSnapshot viaDb = fromDb();

        for (PartsSnapshot s : List.of(viaCsv, viaHttp, viaDb)) {
            assertAll(
                    () -> assertEquals(norm(viaXlsx.woNo()), norm(s.woNo()), "woNo"),
                    () -> assertEquals(norm(viaXlsx.assetNo()), norm(s.assetNo()), "assetNo"),
                    () -> assertEquals(norm(viaXlsx.model()), norm(s.model()), "model"),
                    () -> assertEquals(norm(viaXlsx.suffix()), norm(s.suffix()), "suffix"),
                    () -> assertEquals(norm(viaXlsx.serialNo()), norm(s.serialNo()), "serialNo"),
                    () -> assertEquals(norm(viaXlsx.sku()), norm(s.sku()), "sku"),
                    () -> assertEquals(viaXlsx.onHand(), s.onHand(), "onHand"),
                    () -> assertEquals(viaXlsx.reserved(), s.reserved(), "reserved"),
                    () -> assertEquals(norm(viaXlsx.inTransitEta()), norm(s.inTransitEta()), "inTransitEta"),
                    () -> assertEquals(norm(viaXlsx.location()), norm(s.location()), "location"),
                    () -> assertEquals(norm(viaXlsx.warrantyFrom()), norm(s.warrantyFrom()), "warrantyFrom"),
                    () -> assertEquals(norm(viaXlsx.warrantyTo()), norm(s.warrantyTo()), "warrantyTo"),
                    () -> assertEquals(norm(viaXlsx.vendor()), norm(s.vendor()), "vendor"),
                    () -> assertEquals(norm(viaXlsx.contractNo()), norm(s.contractNo()), "contractNo"));
        }
    }

    @Test
    @DisplayName("出处锚点各指各路来源（文件行号 / 接口路径 / 视图名），不互相冒充")
    void eachSnapshotAnchorsItsOwnSource() {
        PartsSnapshot viaXlsx = fromFile(xlsxFile);
        PartsSnapshot viaHttp = fromHttp();
        PartsSnapshot viaDb = fromDb();
        assertAll(
                () -> assertTrue(viaXlsx.sourceRef().sourceFile().endsWith(".xlsx"),
                        viaXlsx.sourceRef().display()),
                () -> assertEquals(2, viaXlsx.sourceRef().row(), "数据行是 Excel 第 2 行"),
                () -> assertTrue(viaHttp.sourceRef().sourceFile().contains("/api/v1/assets/"),
                        viaHttp.sourceRef().display()),
                () -> assertTrue(viaDb.sourceRef().sourceFile().contains("EQUIPMENT_LEDGER"),
                        viaDb.sourceRef().display()));
        assertNotEquals(viaXlsx.sourceRef(), viaHttp.sourceRef());
        assertNotEquals(viaHttp.sourceRef(), viaDb.sourceRef());
    }

    @Test
    @DisplayName("接口形态真实带上了 Bearer 凭据（资产与库存各用自己的 token）")
    void httpAdapterSendsBearerToken() {
        allAuthHeaders.clear();
        fromHttp();
        assertAll(
                () -> assertTrue(allAuthHeaders.contains("Bearer test-token-eq"),
                        "资产请求应带 EQUIPMENT token：" + allAuthHeaders),
                () -> assertTrue(allAuthHeaders.contains("Bearer test-token-parts"),
                        "库存请求应带 PARTS token：" + allAuthHeaders));
    }

    @Test
    @DisplayName("同一失败场景（缺列）在三路得到同一 problemSlug：source.missing-column")
    void missingColumnHasSameSlugAcrossPaths() throws Exception {
        // 文件路：删掉「备件料号」列的 xlsx
        Path noSku = Files.createTempFile("conformance-nosku-", ".xlsx");
        try (org.apache.poi.ss.usermodel.Workbook wb =
                     new org.apache.poi.xssf.usermodel.XSSFWorkbook()) {
            org.apache.poi.ss.usermodel.Sheet sheet = wb.createSheet("备件库存");
            org.apache.poi.ss.usermodel.Row h = sheet.createRow(0);
            String[] header = {"工单号", "资产编号", "机型", "后缀", "序列号",
                    "在库量", "已占用", "库位"}; // 故意没有备件料号
            for (int i = 0; i < header.length; i++) {
                h.createCell(i).setCellValue(header[i]);
            }
            try (java.io.OutputStream os = Files.newOutputStream(noSku)) {
                wb.write(os);
            }
        }
        HttpProblem fileProblem = assertThrows(HttpProblem.class, () -> fromFile(noSku));

        // 接口路：资产响应缺 serialNo（库存端点给合法行，确保失败发生在资产字段校验）
        HttpServer broken = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        broken.createContext("/api/v1/assets/", exchange ->
                respond(exchange, 200, "{\"assetNo\":\"" + ASSET_NO + "\",\"model\":\"BS-200\"}"));
        broken.createContext("/api/v1/parts", exchange ->
                respond(exchange, 200, "[{\"sku\":\"" + SKU + "\",\"onHand\":2,\"reserved\":1}]"));
        broken.start();
        try {
            HttpInterfaceAdapter.HttpConfig config = new HttpInterfaceAdapter.HttpConfig(
                    "http://127.0.0.1:" + broken.getAddress().getPort(),
                    "http://127.0.0.1:" + broken.getAddress().getPort(),
                    "t1", "t2", 5000);
            HttpProblem httpProblem = assertThrows(HttpProblem.class,
                    () -> new HttpInterfaceAdapter(config).fetchSnapshot(WO_NO, ASSET_NO, SKU, WAREHOUSE));

            // 库视图路：视图缺 SERIAL_NO 列
            Path dbNoColumn = Files.createTempFile("conformance-nocol-", ".sqlite");
            try (Connection conn = DriverManager.getConnection("jdbc:sqlite:" + dbNoColumn);
                 Statement st = conn.createStatement()) {
                st.execute("CREATE TABLE EQUIPMENT_LEDGER (ASSET_NO TEXT, MODEL TEXT, SUFFIX TEXT)");
                st.execute("CREATE TABLE STOCK_OCCUPANCY (SKU TEXT, ON_HAND INTEGER, RESERVED INTEGER)");
            }
            DbViewAdapter.DbConfig dbConfig = new DbViewAdapter.DbConfig(
                    "jdbc:sqlite:" + dbNoColumn, null, null,
                    "jdbc:sqlite:" + dbNoColumn, null, null,
                    "EQUIPMENT_LEDGER", "STOCK_OCCUPANCY", 5000);
            HttpProblem dbProblem = assertThrows(HttpProblem.class,
                    () -> new DbViewAdapter(dbConfig).fetchSnapshot(WO_NO, ASSET_NO, SKU, WAREHOUSE));

            assertAll(
                    () -> assertEquals(ProblemSlugs.SOURCE_MISSING_COLUMN, fileProblem.problemSlug()),
                    () -> assertEquals(ProblemSlugs.SOURCE_MISSING_COLUMN, httpProblem.problemSlug()),
                    () -> assertEquals(ProblemSlugs.SOURCE_MISSING_COLUMN, dbProblem.problemSlug()),
                    () -> assertTrue(fileProblem.detail().contains("备件料号"), fileProblem.detail()),
                    () -> assertTrue(httpProblem.detail().contains("serialNo")
                            || httpProblem.detail().contains("字段"), httpProblem.detail()),
                    () -> assertTrue(dbProblem.detail().contains("serialNo"), dbProblem.detail()));
        } finally {
            broken.stop(0);
        }
    }

    @Test
    @DisplayName("三路失败都落同一错误形状 HttpProblem（slug + 标题 + 详情 + 建议）")
    void allFailuresUseOneProblemShape() {
        HttpProblem p = HttpProblem.of("source.not-found", "找不到", "详情", "建议");
        assertAll(
                () -> assertEquals("source.not-found", p.problemSlug()),
                () -> assertEquals("找不到", p.title()),
                () -> assertEquals("详情", p.detail()),
                () -> assertEquals("建议", p.hint()),
                () -> assertTrue(p.getMessage().contains("source.not-found")));
    }

    @Test
    @DisplayName("凭据掩码：HttpConfig / DbConfig 的 toString 不含 token / 口令明文")
    void configToStringMasksCredentials() {
        HttpInterfaceAdapter.HttpConfig http = new HttpInterfaceAdapter.HttpConfig(
                "http://x", "http://y", "SECRET-TOKEN", "SECRET-PARTS", 100);
        DbViewAdapter.DbConfig db = new DbViewAdapter.DbConfig(
                "jdbc:sqlite:a", "u", "SECRET-DB-PASS", "jdbc:sqlite:b", "u", "SECRET-DB-PASS2",
                "V1", "V2", 100);
        assertAll(
                () -> assertFalse(http.toString().contains("SECRET-TOKEN")),
                () -> assertFalse(http.toString().contains("SECRET-PARTS")),
                () -> assertFalse(db.toString().contains("SECRET-DB-PASS")));
    }
}