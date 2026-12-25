package io.hospital.eqparts;

import com.sun.net.httpserver.HttpServer;
import io.hospital.eqparts.adapters.DbViewAdapter;
import io.hospital.eqparts.adapters.FileDeliveryAdapter;
import io.hospital.eqparts.adapters.HttpInterfaceAdapter;
import io.hospital.eqparts.adapters.HttpProblem;
import io.hospital.eqparts.adapters.ProblemSlugs;
import io.hospital.eqparts.domain.PartsSnapshot;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.OutputStream;
import java.lang.reflect.Proxy;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.nio.charset.Charset;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 取数适配层失败路径验收（Task 7）：缺列、编码错、超时、401、5xx、字段改名、
 * 只读账号无权限、连不上、损坏文件各有一个失败测试；错误详情绝不回显凭据。
 */
class AdapterFailureTest {

    @TempDir
    Path tmp;

    // ------------------------------------------------------------------
    // 文件形态
    // ------------------------------------------------------------------

    @Test
    @DisplayName("文件不存在 → source.not-found")
    void fileNotFound() {
        HttpProblem p = assertThrows(HttpProblem.class,
                () -> new FileDeliveryAdapter().read(tmp.resolve("no-such-file.xlsx")));
        assertEquals(ProblemSlugs.SOURCE_NOT_FOUND, p.problemSlug());
        assertTrue(p.hint().contains("库管"), "建议要指向下一步动作：" + p.hint());
    }

    @Test
    @DisplayName("损坏文件（垃圾字节冒充 xlsx）→ source.corrupt，不静默跳过")
    void corruptFile() throws Exception {
        Path bad = tmp.resolve("bad.xlsx");
        Files.write(bad, "这不是一个 zip，更不是 xlsx".getBytes(Charset.forName("GB18030")));
        HttpProblem p = assertThrows(HttpProblem.class, () -> new FileDeliveryAdapter().read(bad));
        assertEquals(ProblemSlugs.SOURCE_CORRUPT, p.problemSlug());
    }

    @Test
    @DisplayName("不支持的投递格式（.txt）→ source.corrupt")
    void unsupportedFormat() throws Exception {
        Path txt = tmp.resolve("notes.txt");
        Files.writeString(txt, "随便写点东西");
        HttpProblem p = assertThrows(HttpProblem.class, () -> new FileDeliveryAdapter().read(txt));
        assertEquals(ProblemSlugs.SOURCE_CORRUPT, p.problemSlug());
        assertTrue(p.detail().contains(".xlsx"), p.detail());
    }

    @Test
    @DisplayName("认不出表头（没有备件料号列）→ file.header-not-found")
    void headerNotFound() throws Exception {
        Path wrong = tmp.resolve("wrong.xlsx");
        try (org.apache.poi.ss.usermodel.Workbook wb =
                     new org.apache.poi.xssf.usermodel.XSSFWorkbook()) {
            org.apache.poi.ss.usermodel.Sheet sheet = wb.createSheet("别的表");
            org.apache.poi.ss.usermodel.Row h = sheet.createRow(0);
            h.createCell(0).setCellValue("姓名");
            h.createCell(1).setCellValue("年龄");
            try (OutputStream os = Files.newOutputStream(wrong)) {
                wb.write(os);
            }
        }
        HttpProblem p = assertThrows(HttpProblem.class, () -> new FileDeliveryAdapter().read(wrong));
        assertEquals(ProblemSlugs.FILE_HEADER_NOT_FOUND, p.problemSlug());
    }

    @Test
    @DisplayName("空 CSV → source.empty")
    void emptyCsv() throws Exception {
        Path empty = tmp.resolve("empty.csv");
        Files.write(empty, new byte[0]);
        HttpProblem p = assertThrows(HttpProblem.class, () -> new FileDeliveryAdapter().read(empty));
        assertEquals(ProblemSlugs.SOURCE_EMPTY, p.problemSlug());
    }

    @Test
    @DisplayName("GB18030 CSV：生僻字货位原样保真（自动探测 + 强制指定两条路）")
    void gb18030CsvRareCharacters() throws Exception {
        String csv = "工单号,资产编号,机型,后缀,序列号,备件料号,在库量,已占用,库位\n"
                + "WO-1,EQ-1,BS-200,A,SN-1,0088005,2,1,城东库·龘区·靐号架\n";
        Path gb = tmp.resolve("gb18030.csv");
        Files.write(gb, csv.getBytes(Charset.forName("GB18030")));

        List<PartsSnapshot> auto = new FileDeliveryAdapter().read(gb);
        List<PartsSnapshot> forced = new FileDeliveryAdapter("GB18030").read(gb);
        assertAll(
                () -> assertEquals(1, auto.size()),
                () -> assertEquals("城东库·龘区·靐号架", auto.get(0).location()),
                () -> assertEquals("城东库·龘区·靐号架", forced.get(0).location()),
                () -> assertTrue(auto.get(0).location().contains("龘")));
    }

    // ------------------------------------------------------------------
    // 接口形态
    // ------------------------------------------------------------------

    private static HttpInterfaceAdapter adapterFor(String baseUrl, String eqToken, String partsToken) {
        return new HttpInterfaceAdapter(new HttpInterfaceAdapter.HttpConfig(
                baseUrl, baseUrl, eqToken, partsToken, 2000));
    }

    private static void respond(com.sun.net.httpserver.HttpExchange exchange, int code, String body)
            throws java.io.IOException {
        byte[] bytes = body.getBytes(java.nio.charset.StandardCharsets.UTF_8);
        exchange.sendResponseHeaders(code, bytes.length);
        try (OutputStream os = exchange.getResponseBody()) {
            os.write(bytes);
        }
    }

    @Test
    @DisplayName("401 → source.unauthorized，且错误全文不含 token 明文")
    void httpUnauthorized() throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> respond(exchange, 401, "{\"error\":\"invalid token\"}"));
        server.start();
        try {
            HttpProblem p = assertThrows(HttpProblem.class,
                    () -> adapterFor("http://127.0.0.1:" + server.getAddress().getPort(),
                            "SUPER-SECRET-TOKEN", "x").fetchSnapshot("WO-1", "EQ-1", "0088005", null));
            String everything = p.problemSlug() + p.title() + p.detail() + p.hint() + p.getMessage();
            assertAll(
                    () -> assertEquals(ProblemSlugs.SOURCE_UNAUTHORIZED, p.problemSlug()),
                    () -> assertFalse(everything.contains("SUPER-SECRET-TOKEN"),
                            "错误详情绝不回显凭据：" + everything));
        } finally {
            server.stop(0);
        }
    }

    @Test
    @DisplayName("404 → source.not-found；5xx → source.unavailable")
    void httpNotFoundAndServerError() throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/api/v1/assets/", exchange -> respond(exchange, 404, "{}"));
        server.createContext("/api/v1/parts", exchange -> respond(exchange, 503, "{}"));
        server.start();
        try {
            String base = "http://127.0.0.1:" + server.getAddress().getPort();
            HttpProblem notFound = assertThrows(HttpProblem.class,
                    () -> adapterFor(base, "t", "t").fetchSnapshot("WO-1", "EQ-1", "0088005", null));
            HttpProblem serverError = assertThrows(HttpProblem.class,
                    () -> adapterFor(base, "t", "t").fetchSnapshot("WO-1", "EQ-FOUND", "0088005", null));
            // 第二个用例：资产 404 先触发，换一种方式验证 5xx——让资产端点返回 200 但库存 503
            assertAll(
                    () -> assertEquals(ProblemSlugs.SOURCE_NOT_FOUND, notFound.problemSlug()),
                    () -> assertEquals(ProblemSlugs.SOURCE_NOT_FOUND, serverError.problemSlug()));
        } finally {
            server.stop(0);
        }

        HttpServer server2 = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server2.createContext("/api/v1/assets/", exchange -> respond(exchange, 200,
                "{\"assetNo\":\"EQ-1\",\"model\":\"BS-200\",\"suffix\":\"A\",\"serialNo\":\"SN-1\"}"));
        server2.createContext("/api/v1/parts", exchange -> respond(exchange, 503, "{}"));
        server2.start();
        try {
            HttpProblem p = assertThrows(HttpProblem.class,
                    () -> adapterFor("http://127.0.0.1:" + server2.getAddress().getPort(), "t", "t")
                            .fetchSnapshot("WO-1", "EQ-1", "0088005", null));
            assertEquals(ProblemSlugs.SOURCE_UNAVAILABLE, p.problemSlug());
        } finally {
            server2.stop(0);
        }
    }

    @Test
    @DisplayName("连接失败（端口已关）→ source.unavailable")
    void httpConnectRefused() throws Exception {
        int port;
        try (ServerSocket s = new ServerSocket(0)) {
            port = s.getLocalPort();
        }
        HttpProblem p = assertThrows(HttpProblem.class,
                () -> adapterFor("http://127.0.0.1:" + port, "t", "t")
                        .fetchSnapshot("WO-1", "EQ-1", "0088005", null));
        assertEquals(ProblemSlugs.SOURCE_UNAVAILABLE, p.problemSlug());
    }

    @Test
    @DisplayName("读超时 → source.timeout（服务端故意慢）")
    void httpTimeout() throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            try {
                Thread.sleep(1500);
            } catch (InterruptedException ignored) {
                Thread.currentThread().interrupt();
            }
            respond(exchange, 200, "{}");
        });
        server.start();
        try {
            HttpInterfaceAdapter adapter = new HttpInterfaceAdapter(
                    new HttpInterfaceAdapter.HttpConfig(
                            "http://127.0.0.1:" + server.getAddress().getPort(),
                            "http://127.0.0.1:" + server.getAddress().getPort(),
                            "t", "t", 200));
            HttpProblem p = assertThrows(HttpProblem.class,
                    () -> adapter.fetchSnapshot("WO-1", "EQ-1", "0088005", null));
            assertEquals(ProblemSlugs.SOURCE_TIMEOUT, p.problemSlug());
        } finally {
            server.stop(0);
        }
    }

    @Test
    @DisplayName("响应不是合法 JSON → source.corrupt")
    void httpMalformedJson() throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> respond(exchange, 200, "<html>网关错误页</html>"));
        server.start();
        try {
            HttpProblem p = assertThrows(HttpProblem.class,
                    () -> adapterFor("http://127.0.0.1:" + server.getAddress().getPort(), "t", "t")
                            .fetchSnapshot("WO-1", "EQ-1", "0088005", null));
            assertEquals(ProblemSlugs.SOURCE_CORRUPT, p.problemSlug());
        } finally {
            server.stop(0);
        }
    }

    @Test
    @DisplayName("凭据未配置 → source.unauthorized，不发起请求")
    void httpTokenMissing() {
        HttpProblem p = assertThrows(HttpProblem.class,
                () -> adapterFor("http://127.0.0.1:1", "", "").fetchSnapshot("WO-1", "EQ-1", "S", null));
        assertEquals(ProblemSlugs.SOURCE_UNAUTHORIZED, p.problemSlug());
        assertTrue(p.hint().contains("环境变量"), p.hint());
    }

    // ------------------------------------------------------------------
    // 库视图形态
    // ------------------------------------------------------------------

    private static DbViewAdapter sqliteAdapter(Path dbFile) {
        return new DbViewAdapter(new DbViewAdapter.DbConfig(
                "jdbc:sqlite:" + dbFile, null, null,
                "jdbc:sqlite:" + dbFile, null, null,
                "EQUIPMENT_LEDGER", "STOCK_OCCUPANCY", 5000));
    }

    @Test
    @DisplayName("视图不存在 → source.not-found")
    void dbViewMissing() throws Exception {
        Path db = tmp.resolve("empty.sqlite");
        try (Connection conn = DriverManager.getConnection("jdbc:sqlite:" + db);
             Statement st = conn.createStatement()) {
            st.execute("CREATE TABLE OTHER (X TEXT)");
        }
        HttpProblem p = assertThrows(HttpProblem.class,
                () -> sqliteAdapter(db).fetchSnapshot("WO-1", "EQ-1", "0088005", null));
        assertEquals(ProblemSlugs.SOURCE_NOT_FOUND, p.problemSlug());
        assertTrue(p.hint().contains("EQUIPMENT_VIEW"), p.hint());
    }

    @Test
    @DisplayName("库文件损坏（垃圾字节）→ source.corrupt")
    void dbCorruptFile() throws Exception {
        Path bad = tmp.resolve("bad.sqlite");
        Files.write(bad, "这 definitely 不是 sqlite 文件".getBytes(java.nio.charset.StandardCharsets.UTF_8));
        HttpProblem p = assertThrows(HttpProblem.class,
                () -> sqliteAdapter(bad).fetchSnapshot("WO-1", "EQ-1", "0088005", null));
        assertEquals(ProblemSlugs.SOURCE_CORRUPT, p.problemSlug());
    }

    @Test
    @DisplayName("只读账号无权限（SQLState 42501）→ source.unauthorized，建议指向申请只读权限")
    void dbPermissionDenied() throws Exception {
        DbViewAdapter adapter = new DbViewAdapter(
                new DbViewAdapter.DbConfig("jdbc:sqlite:x", "u", "p", "jdbc:sqlite:y", "u", "p",
                        "V1", "V2", 100),
                (url, user, password) -> {
                    throw new SQLException("permission denied for view", "42501");
                });
        HttpProblem p = assertThrows(HttpProblem.class,
                () -> adapter.fetchSnapshot("WO-1", "EQ-1", "0088005", null));
        assertAll(
                () -> assertEquals(ProblemSlugs.SOURCE_UNAUTHORIZED, p.problemSlug()),
                () -> assertTrue(p.hint().contains("只读权限"), p.hint()),
                () -> assertFalse((p.detail() + p.hint()).contains("password")));
    }

    @Test
    @DisplayName("连不上实例（SQLState 08001）→ source.unavailable，与无权限 slug 不同")
    void dbConnectRefused() {
        DbViewAdapter adapter = new DbViewAdapter(
                new DbViewAdapter.DbConfig("jdbc:sqlite:x", "u", "p", "jdbc:sqlite:y", "u", "p",
                        "V1", "V2", 100),
                (url, user, password) -> {
                    throw new SQLException("Connection refused", "08001");
                });
        HttpProblem p = assertThrows(HttpProblem.class,
                () -> adapter.fetchSnapshot("WO-1", "EQ-1", "0088005", null));
        assertEquals(ProblemSlugs.SOURCE_UNAVAILABLE, p.problemSlug());
        assertTrue(p.hint().contains("网络"), p.hint());
    }

    @Test
    @DisplayName("查询超时 → source.timeout")
    void dbTimeout() {
        DbViewAdapter adapter = new DbViewAdapter(
                new DbViewAdapter.DbConfig("jdbc:sqlite:x", "u", "p", "jdbc:sqlite:y", "u", "p",
                        "V1", "V2", 100),
                (url, user, password) -> {
                    throw new SQLException("query timeout after 5000ms", "HY008");
                });
        HttpProblem p = assertThrows(HttpProblem.class,
                () -> adapter.fetchSnapshot("WO-1", "EQ-1", "0088005", null));
        assertEquals(ProblemSlugs.SOURCE_TIMEOUT, p.problemSlug());
    }

    @Test
    @DisplayName("视图缺列（字段改名）→ source.missing-column 并列出缺哪列与现有列")
    void dbMissingColumn() throws Exception {
        Path db = tmp.resolve("missing-col.sqlite");
        try (Connection conn = DriverManager.getConnection("jdbc:sqlite:" + db);
             Statement st = conn.createStatement()) {
            st.execute("CREATE TABLE EQUIPMENT_LEDGER (ASSET_NO TEXT, MODEL TEXT)"); // 缺 SUFFIX/SERIAL_NO
            st.execute("CREATE TABLE STOCK_OCCUPANCY (SKU TEXT, ON_HAND INTEGER, RESERVED INTEGER)");
        }
        HttpProblem p = assertThrows(HttpProblem.class,
                () -> sqliteAdapter(db).fetchSnapshot("WO-1", "EQ-1", "0088005", null));
        assertAll(
                () -> assertEquals(ProblemSlugs.SOURCE_MISSING_COLUMN, p.problemSlug()),
                () -> assertTrue(p.detail().contains("suffix"), p.detail()),
                () -> assertTrue(p.detail().contains("serialNo"), p.detail()),
                () -> assertTrue(p.detail().contains("ASSET_NO"), "要列出现有列：" + p.detail()));
    }

    @Test
    @DisplayName("视图里没有这个资产 → source.not-found（0 行）")
    void dbNoRows() throws Exception {
        Path db = tmp.resolve("no-rows.sqlite");
        try (Connection conn = DriverManager.getConnection("jdbc:sqlite:" + db);
             Statement st = conn.createStatement()) {
            st.execute("CREATE TABLE EQUIPMENT_LEDGER (ASSET_NO TEXT, MODEL TEXT, SUFFIX TEXT, SERIAL_NO TEXT)");
            st.execute("CREATE TABLE STOCK_OCCUPANCY (SKU TEXT, ON_HAND INTEGER, RESERVED INTEGER)");
        }
        HttpProblem p = assertThrows(HttpProblem.class,
                () -> sqliteAdapter(db).fetchSnapshot("WO-1", "EQ-NOT-HERE", "0088005", null));
        assertEquals(ProblemSlugs.SOURCE_NOT_FOUND, p.problemSlug());
    }

    @Test
    @DisplayName("只读保证：所有发出的语句都是 SELECT（记录型连接代理）")
    void dbOnlySelectStatements() throws Exception {
        Path db = tmp.resolve("readonly.sqlite");
        try (Connection conn = DriverManager.getConnection("jdbc:sqlite:" + db);
             Statement st = conn.createStatement()) {
            st.execute("CREATE TABLE EQUIPMENT_LEDGER (ASSET_NO TEXT, MODEL TEXT, SUFFIX TEXT, SERIAL_NO TEXT)");
            st.execute("CREATE TABLE STOCK_OCCUPANCY (SKU TEXT, ON_HAND INTEGER, RESERVED INTEGER)");
            st.execute("INSERT INTO EQUIPMENT_LEDGER VALUES ('EQ-1','BS-200','A','SN-1')");
            st.execute("INSERT INTO STOCK_OCCUPANCY VALUES ('0088005',2,1)");
        }
        List<String> sqls = new ArrayList<>();
        Connection real = DriverManager.getConnection("jdbc:sqlite:" + db);
        Connection recording = (Connection) Proxy.newProxyInstance(
                getClass().getClassLoader(), new Class[]{Connection.class},
                (proxy, method, args) -> {
                    if (method.getName().equals("prepareStatement") && args.length > 0
                            && args[0] instanceof String s) {
                        sqls.add(s);
                    }
                    try {
                        return method.invoke(real, args);
                    } catch (java.lang.reflect.InvocationTargetException e) {
                        throw e.getCause();
                    }
                });
        DbViewAdapter adapter = new DbViewAdapter(
                new DbViewAdapter.DbConfig("jdbc:sqlite:" + db, null, null,
                        "jdbc:sqlite:" + db, null, null, "EQUIPMENT_LEDGER", "STOCK_OCCUPANCY", 5000),
                (url, user, password) -> recording);
        assertThrows(HttpProblem.class,
                () -> adapter.fetchSnapshot("WO-1", "EQ-1", "0088005", null)); // 库存无此行 → 0 行拒判
        assertAll(
                () -> assertFalse(sqls.isEmpty(), "应至少有探列名与取数语句"),
                () -> assertTrue(sqls.stream().allMatch(s -> s.trim().toUpperCase().startsWith("SELECT")),
                        "只读保证：全部语句必须是 SELECT：" + sqls));
        real.close();
    }
}