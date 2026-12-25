package io.hospital.eqparts;

import io.hospital.eqparts.adapters.DbViewAdapter;
import io.hospital.eqparts.adapters.HttpProblem;
import io.hospital.eqparts.adapters.ProblemSlugs;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 数据库视图形态深化验收（Task 36，adapters v4）：四类边界用例——
 * 多 schema 查询 / 字段改名映射 / 只读账号无权限 / 连不上实例——各有独立测试；
 * 另加连接与查询超时分别设置 + 口令零明文（toString 掩码 + 错误路径不泄漏）。
 * 替身只在 src/test 下。
 */
class DbDeepeningTest {

    /** 每次运行独立临时目录（旧库文件残留会让 CREATE TABLE 撞「already exists」）。 */
    @org.junit.jupiter.api.io.TempDir
    private Path tmp;

    private static DbViewAdapter.DbConfig config(String equipUrl, String partsUrl,
                                                 String equipView, String partsView) {
        return new DbViewAdapter.DbConfig(equipUrl, "ro_user", "S3cr3t-Pass",
                partsUrl, "ro_user", "S3cr3t-Pass", equipView, partsView, 5000, 3000);
    }

    @Test
    @DisplayName("边界 1/4 多 schema 查询：视图名支持 schema 限定 + 跨实例（两个库地址）合并快照")
    void multiSchemaAndCrossInstance() throws Exception {
        // 1a SQL 构建：schema 限定视图名进 SQL，且只有 SELECT。
        String schemaView = "HISDB.dbo.EQUIPMENT_LEDGER";
        assertAll(
                () -> assertTrue(DbViewAdapter.probeSql(schemaView)
                        .contains("FROM HISDB.dbo.EQUIPMENT_LEDGER"),
                        "schema 限定视图名要进探列 SQL"),
                () -> assertTrue(DbViewAdapter.selectSql(schemaView, "ASSET_NO", null)
                        .startsWith("SELECT"), "取数 SQL 必须是 SELECT"),
                () -> assertTrue(DbViewAdapter.selectSql(schemaView, "ASSET_NO", "WAREHOUSE_ID")
                        .contains("AND WAREHOUSE_ID = ?"), "附加过滤进 WHERE"));

        // 1b 跨实例：资产视图在 A 库、库存视图在 B 库（不同 URL）→ 合并同一快照。
        Path dbA = tmp.resolve("instance-a.sqlite");
        Path dbB = tmp.resolve("instance-b.sqlite");
        try (Connection conn = DriverManager.getConnection("jdbc:sqlite:" + dbA);
             Statement st = conn.createStatement()) {
            st.execute("CREATE TABLE EQUIPMENT_LEDGER (ASSET_NO TEXT, MODEL TEXT, SUFFIX TEXT, "
                    + "SERIAL_NO TEXT, WARRANTY_FROM TEXT, WARRANTY_TO TEXT, VENDOR TEXT, CONTRACT_NO TEXT)");
            st.execute("INSERT INTO EQUIPMENT_LEDGER VALUES ('EQ-1','BS-200','A','SN-1',"
                    + "'2026-01-01','2026-12-31','示例医疗','HT-1')");
        }
        try (Connection conn = DriverManager.getConnection("jdbc:sqlite:" + dbB);
             Statement st = conn.createStatement()) {
            st.execute("CREATE TABLE STOCK_OCCUPANCY (SKU TEXT, ON_HAND INTEGER, RESERVED INTEGER, "
                    + "IN_TRANSIT_ETA TEXT, LOCATION TEXT, WAREHOUSE_ID TEXT)");
            st.execute("INSERT INTO STOCK_OCCUPANCY VALUES ('0088005',2,1,'','城东库·A区·1号架','W1')");
        }
        DbViewAdapter adapter = new DbViewAdapter(
                config("jdbc:sqlite:" + dbA, "jdbc:sqlite:" + dbB,
                        "EQUIPMENT_LEDGER", "STOCK_OCCUPANCY"));
        var snapshot = adapter.fetchSnapshot("WO-1", "EQ-1", "0088005", "W1");
        assertAll(
                () -> assertEquals("EQ-1", snapshot.assetNo(), "资产来自 A 实例"),
                () -> assertEquals("BS-200", snapshot.model()),
                () -> assertEquals("0088005", snapshot.sku(), "库存来自 B 实例"),
                () -> assertEquals(2, snapshot.onHand()),
                () -> assertEquals(1, snapshot.reserved()),
                () -> assertEquals("城东库·A区·1号架", snapshot.location()));
    }

    @Test
    @DisplayName("边界 2/4 字段改名：映射表命中即取；未命中报「字段已改名」并列出新旧列名")
    void renamedColumnsUseMappingOrReportBothNames() throws Exception {
        Path db = tmp.resolve("renamed.sqlite");
        try (Connection conn = DriverManager.getConnection("jdbc:sqlite:" + db);
             Statement st = conn.createStatement()) {
            // 全改名视图：四个必填列都不在内置别名里。
            st.execute("CREATE TABLE EQUIPMENT_LEDGER (EQUIP_CODE TEXT, DEVICE_TYPE TEXT, "
                    + "SUFFIX_TAG TEXT, SERIAL_ID TEXT)");
            st.execute("INSERT INTO EQUIPMENT_LEDGER VALUES ('EQ-1','BS-200','A','SN-1')");
            st.execute("CREATE TABLE STOCK_OCCUPANCY (SKU TEXT, ON_HAND INTEGER, RESERVED INTEGER)");
            st.execute("INSERT INTO STOCK_OCCUPANCY VALUES ('0088005',2,1)");
        }
        DbViewAdapter noMapping = new DbViewAdapter(
                config("jdbc:sqlite:" + db, "jdbc:sqlite:" + db,
                        "EQUIPMENT_LEDGER", "STOCK_OCCUPANCY"));
        HttpProblem problem = assertThrows(HttpProblem.class,
                () -> noMapping.readAssetRow("EQ-1"));
        assertAll(
                () -> assertEquals(ProblemSlugs.SOURCE_MISSING_COLUMN, problem.problemSlug()),
                () -> assertTrue(problem.title().contains("字段已改名"), problem.title()),
                () -> assertTrue(problem.detail().contains("assetNo"), "旧（期望）列名要点名"),
                () -> assertTrue(problem.detail().contains("EQUIP_CODE"),
                        "新（实际）列名要点名：" + problem.detail()),
                () -> assertTrue(problem.detail().contains("DEVICE_TYPE"), problem.detail()));

        // 映射表命中：EQUIP_CODE→assetNo 等四列 → 照常解析。
        Map<String, String> renames = Map.of(
                "EQUIP_CODE", "assetNo",
                "DEVICE_TYPE", "model",
                "SUFFIX_TAG", "suffix",
                "SERIAL_ID", "serialNo");
        DbViewAdapter withMapping = new DbViewAdapter(
                config("jdbc:sqlite:" + db, "jdbc:sqlite:" + db,
                        "EQUIPMENT_LEDGER", "STOCK_OCCUPANCY"), renames);
        Map<String, Object> row = withMapping.readAssetRow("EQ-1");
        assertAll(
                () -> assertEquals("EQ-1", row.get("assetNo")),
                () -> assertEquals("BS-200", row.get("model")),
                () -> assertEquals("A", row.get("suffix")),
                () -> assertEquals("SN-1", row.get("serialNo")));
    }

    @Test
    @DisplayName("边界 3/4 只读账号无权限（42501）→ source.unauthorized，文案指向申请只读权限")
    void permissionDeniedDifferentFromConnectFailure() {
        DbViewAdapter adapter = new DbViewAdapter(
                config("jdbc:sqlite:x", "jdbc:sqlite:y", "V1", "V2"),
                (url, user, password) -> {
                    throw new SQLException("permission denied for view V1", "42501");
                });
        HttpProblem problem = assertThrows(HttpProblem.class,
                () -> adapter.readAssetRow("EQ-1"));
        assertAll(
                () -> assertEquals(ProblemSlugs.SOURCE_UNAUTHORIZED, problem.problemSlug()),
                () -> assertTrue(problem.hint().contains("只读权限"), problem.hint()),
                () -> assertTrue(problem.hint().contains("DBA"), problem.hint()),
                () -> assertFalse((problem.detail() + problem.hint()).contains("S3cr3t-Pass"),
                        "错误路径不得泄漏口令"));
    }

    @Test
    @DisplayName("边界 4/4 连不上实例（08001）→ source.unavailable，与无权限 slug 不同、文案指向网络实例")
    void connectRefusedDifferentSlug() {
        DbViewAdapter adapter = new DbViewAdapter(
                config("jdbc:sqlite:x", "jdbc:sqlite:y", "V1", "V2"),
                (url, user, password) -> {
                    throw new SQLException("Connection refused to instance", "08001");
                });
        HttpProblem problem = assertThrows(HttpProblem.class,
                () -> adapter.readAssetRow("EQ-1"));
        assertAll(
                () -> assertEquals(ProblemSlugs.SOURCE_UNAVAILABLE, problem.problemSlug()),
                () -> assertTrue(problem.hint().contains("网络"), problem.hint()),
                () -> assertTrue(problem.hint().contains("实例"), problem.hint()),
                () -> assertFalse(ProblemSlugs.SOURCE_UNAVAILABLE.equals(
                        ProblemSlugs.SOURCE_UNAUTHORIZED), "两种失败 slug 必须不同"));
    }

    @Test
    @DisplayName("连接与查询超时分别设置：$DB_CONNECT_TIMEOUT_MS / $DB_QUERY_TIMEOUT_MS 独立生效")
    void connectAndQueryTimeoutsSeparate() {
        var cfg = DbViewAdapter.DbConfig.fromEnvironment(Map.of(
                "EQUIPMENT_DB_URL", "jdbc:sqlite:a", "PARTS_DB_URL", "jdbc:sqlite:b",
                "EQUIPMENT_DB_USER", "u", "PARTS_DB_USER", "u",
                "EQUIPMENT_DB_PASSWORD", "p", "PARTS_DB_PASSWORD", "p",
                "DB_QUERY_TIMEOUT_MS", "8000", "DB_CONNECT_TIMEOUT_MS", "2500"));
        assertAll(
                () -> assertEquals(8000, cfg.queryTimeoutMs(), "查询超时独立配置"),
                () -> assertEquals(2500, cfg.connectTimeoutMs(), "连接超时独立配置"),
                () -> assertFalse(cfg.queryTimeoutMs() == cfg.connectTimeoutMs()),
                () -> assertEquals("2", cfg.connectionProperties().getProperty("loginTimeout"),
                        "loginTimeout = 连接超时秒数（生产 DriverManager 接线用）"));
        // 缺省值：查询 5000 / 连接 3000。
        var defaults = DbViewAdapter.DbConfig.fromEnvironment(Map.of(
                "EQUIPMENT_DB_URL", "jdbc:sqlite:a", "PARTS_DB_URL", "jdbc:sqlite:b"));
        assertAll(
                () -> assertEquals(5000, defaults.queryTimeoutMs()),
                () -> assertEquals(3000, defaults.connectTimeoutMs()));
    }

    @Test
    @DisplayName("口令零明文：DbConfig toString 掩码，查询超时与连接超时分别走 setQueryTimeout/loginTimeout")
    void passwordNeverInPlaintext() {
        DbViewAdapter.DbConfig cfg = config("jdbc:sqlite:a", "jdbc:sqlite:b", "V1", "V2");
        String dumped = cfg.toString();
        assertAll(
                () -> assertFalse(dumped.contains("S3cr3t-Pass"), "toString 不得含口令明文"),
                () -> assertTrue(dumped.contains("(已掩码)"), "要标掩码"),
                () -> assertTrue(dumped.contains("connectTimeoutMs=3000"), "连接超时可查"));
        // 只读保证：构建器产物全是 SELECT（探列 + 取数），不开写事务。
        assertAll(
                () -> assertTrue(DbViewAdapter.probeSql("V1").startsWith("SELECT")),
                () -> assertTrue(DbViewAdapter.selectSql("V1", "SKU", null).startsWith("SELECT")));
    }
}