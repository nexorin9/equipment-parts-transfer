package io.hospital.eqparts;

import io.hospital.eqparts.audit.BackupManager;
import io.hospital.eqparts.audit.IdempotencyStore;
import io.hospital.eqparts.audit.LocalStore;
import io.hospital.eqparts.audit.SchemaMigrator;
import io.hospital.eqparts.audit.SchemaMigrator.Migration;
import io.hospital.eqparts.audit.SchemaMigrator.MigrationReport;
import io.hospital.eqparts.audit.SqliteThreadRepository;
import io.hospital.eqparts.domain.AgentMode;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * schema 版本迁移链验收（Task 41，audit v4）：三类边界用例——
 * 升级链（v1 备份升级到当前版本且数据条数一致）/ 迁移失败回滚
 * （旧库仍可读且版本号未变、无半迁移状态）/ 多工作目录隔离（两套目录
 * 数据互不可见）；另加备份兼容（读旧写新：v1 格式备份被当前版本读取）。
 */
class AuditMigrationTest {

    private Path tmp;

    @BeforeEach
    void setUp() throws IOException {
        tmp = Files.createTempDirectory("schema-migration-");
    }

    /** 造一个 v1 库：旧六表 + 数据行；无 draft_versions/pending_writeback/schema_version → 推断 v1。 */
    private static Path buildV1Db(Path dir, String name) throws SQLException {
        Path db = dir.resolve(name);
        try (Connection conn = DriverManager.getConnection("jdbc:sqlite:" + db);
             Statement st = conn.createStatement()) {
            st.execute("CREATE TABLE threads (thread_id TEXT PRIMARY KEY, wo_no TEXT NOT NULL, "
                    + "asset_no TEXT NOT NULL, status TEXT NOT NULL, mode TEXT NOT NULL, "
                    + "created_at TEXT NOT NULL, updated_at TEXT NOT NULL)");
            st.execute("CREATE TABLE events (seq INTEGER PRIMARY KEY AUTOINCREMENT, "
                    + "thread_id TEXT NOT NULL, type TEXT NOT NULL, payload TEXT NOT NULL, "
                    + "at TEXT NOT NULL)");
            st.execute("CREATE TABLE tool_calls (id INTEGER PRIMARY KEY AUTOINCREMENT, "
                    + "thread_id TEXT NOT NULL, tool_name TEXT NOT NULL, args_json TEXT, "
                    + "outcome TEXT NOT NULL, detail TEXT, at TEXT NOT NULL)");
            st.execute("CREATE TABLE drafts (thread_id TEXT PRIMARY KEY, draft_no TEXT NOT NULL, "
                    + "version INTEGER NOT NULL DEFAULT 1, draft_json TEXT NOT NULL, "
                    + "saved_at TEXT NOT NULL)");
            st.execute("CREATE TABLE idempotency_keys (idem_key TEXT PRIMARY KEY, "
                    + "wo_no TEXT NOT NULL, sku TEXT NOT NULL, batch_key TEXT NOT NULL, "
                    + "receipt_no TEXT, state TEXT NOT NULL DEFAULT 'PENDING', "
                    + "created_at TEXT NOT NULL, updated_at TEXT NOT NULL)");
            st.execute("CREATE TABLE audit_chain (id INTEGER PRIMARY KEY AUTOINCREMENT, "
                    + "thread_id TEXT NOT NULL, seq INTEGER NOT NULL, entry_hash TEXT NOT NULL, "
                    + "prev_hash TEXT NOT NULL, at TEXT NOT NULL)");
            st.execute("INSERT INTO threads VALUES ('TH-V1','WO-V1','EQ-V1',"
                    + "'AWAITING_CONFIRMATION','PLAN','t','t')");
            st.execute("INSERT INTO events(seq,thread_id,type,payload,at) "
                    + "VALUES (1,'TH-V1','TURN_STARTED','第 1 轮','t')");
            st.execute("INSERT INTO events(seq,thread_id,type,payload,at) "
                    + "VALUES (2,'TH-V1','RECEIPT','回执号 RCPT-V1','t')");
            st.execute("INSERT INTO idempotency_keys VALUES ('k-v1','WO-V1','0088005',"
                    + "'DRAFT-V1-v1','RCPT-V1','ACCEPTED','t','t')");
        }
        return db;
    }

    private static boolean tableExists(Connection conn, String table) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement(
                "SELECT name FROM sqlite_master WHERE type='table' AND name=?")) {
            ps.setString(1, table);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next();
            }
        }
    }

    private static int countRows(Connection conn, String table) throws SQLException {
        try (Statement st = conn.createStatement();
             ResultSet rs = st.executeQuery("SELECT COUNT(*) FROM " + table)) {
            return rs.next() ? rs.getInt(1) : 0;
        }
    }

    @Test
    @DisplayName("边界 1/3 升级链：v1 库升级到 v2，数据条数一致，迁移日志落 logDir，升级后当前版本可正常打开")
    void upgradeChainKeepsDataConsistent() throws Exception {
        Path db = buildV1Db(tmp, "v1.sqlite");
        Path logDir = tmp.resolve("logs"); // round 根 logs/ 口径（部署方给定）
        assertEquals(1, SchemaMigrator.readVersion(db), "v1 库推断版本 1");

        MigrationReport report = SchemaMigrator.upgrade(db, logDir);
        assertAll(
                () -> assertEquals(1, report.fromVersion()),
                () -> assertEquals(2, report.toVersion(), "升级到 v2"),
                () -> assertFalse(report.rolledBack()),
                () -> assertEquals(1, report.steps().size()),
                () -> assertTrue(report.steps().get(0).contains("draft_versions")),
                () -> assertTrue(Files.exists(report.logFile()), "迁移日志落盘"),
                () -> assertTrue(report.logFile().toAbsolutePath().startsWith(
                        logDir.toAbsolutePath()), "日志落 logDir（不进项目子目录）"),
                () -> assertTrue(report.logLines().stream()
                        .anyMatch(l -> l.contains("完成") && l.contains("v2"))),
                () -> assertEquals(2, SchemaMigrator.readVersion(db), "版本号写 2"));

        // v2 表存在 + 数据条数一致（升级不丢数据）。
        try (Connection conn = DriverManager.getConnection("jdbc:sqlite:" + db)) {
            assertAll(
                    () -> assertTrue(tableExists(conn, "draft_versions"), "draft_versions 建出"),
                    () -> assertTrue(tableExists(conn, "pending_writeback"), "pending_writeback 建出"),
                    () -> assertEquals(1, countRows(conn, "threads")),
                    () -> assertEquals(2, countRows(conn, "events")),
                    () -> assertEquals(1, countRows(conn, "idempotency_keys")));
        }

        // 升级后的库当前版本可正常打开（读旧写新）：线程与幂等键完好。
        try (LocalStore store = LocalStore.open(db)) {
            SqliteThreadRepository repo = new SqliteThreadRepository(store);
            IdempotencyStore keys = new IdempotencyStore(store);
            assertAll(
                    () -> assertNotNull(repo.loadThread("TH-V1")),
                    () -> assertEquals("WO-V1", repo.loadThread("TH-V1").woNo()),
                    () -> assertEquals("RCPT-V1", keys.find("k-v1").orElseThrow().receiptNo()),
                    () -> assertTrue(repo.events("TH-V1").size() >= 2));
            // 写新：升级后照常追加事件与版本链。
            repo.appendEvent("TH-V1", "QUESTION_ASKED", "升级后追问");
            assertTrue(repo.events("TH-V1").size() >= 3);
        }
    }

    @Test
    @DisplayName("边界 2/3 迁移失败回滚：注入失败 → 该步回滚，旧库仍可读、版本号未变、无半迁移状态")
    void failedMigrationRollsBack() throws Exception {
        Path db = buildV1Db(tmp, "v1-fail.sqlite");
        Path logDir = tmp.resolve("logs-fail");

        // 注入失败：第一步 DDL 成功、第二步抛错（模拟半路失败）。
        Migration failing = new Migration() {
            @Override
            public int fromVersion() {
                return 1;
            }

            @Override
            public int toVersion() {
                return 2;
            }

            @Override
            public String description() {
                return "v1→v2（注入失败）";
            }

            @Override
            public void migrate(Connection conn) throws SQLException {
                try (Statement st = conn.createStatement()) {
                    // 先建一张表（事务内），再抛错——验证回滚把它也撤掉。
                    st.execute("CREATE TABLE IF NOT EXISTS draft_versions (thread_id TEXT)");
                }
                throw new SQLException("注入失败：磁盘满");
            }
        };
        MigrationReport report = SchemaMigrator.upgrade(db, logDir, List.of(failing));
        assertAll(
                () -> assertEquals(1, report.fromVersion()),
                () -> assertEquals(1, report.toVersion(), "版本号未变（回滚）"),
                () -> assertTrue(report.rolledBack()),
                () -> assertNotNull(report.rollbackReason()),
                () -> assertTrue(report.rollbackReason().contains("注入失败"),
                        report.rollbackReason()),
                () -> assertTrue(report.logLines().stream().anyMatch(l -> l.contains("回滚"))));

        // 旧库仍可读 + 无半迁移状态（失败步的 DDL 与版本表都回滚）。
        try (Connection conn = DriverManager.getConnection("jdbc:sqlite:" + db)) {
            assertAll(
                    () -> assertEquals(1, countRows(conn, "threads"), "旧库可读"),
                    () -> assertFalse(tableExists(conn, "draft_versions"),
                            "失败步内建的表已回滚（无半迁移）"),
                    () -> assertFalse(tableExists(conn, "pending_writeback")),
                    () -> assertFalse(tableExists(conn, "schema_version"),
                            "版本表未写入（回滚）"),
                    () -> assertEquals(1, SchemaMigrator.readVersion(db), "版本推断仍 v1"));
        }
    }

    @Test
    @DisplayName("边界 3/3 多目录隔离：按机器与库房分目录，两套数据互不可见")
    void multiDirectoryIsolation() throws Exception {
        Path rootA = tmp.resolve("machine-A/warehouse-1");
        Path rootB = tmp.resolve("machine-B/warehouse-2");
        // 工作目录按机器与库房分目录（data / index / screenshots / logs）。
        for (Path root : List.of(rootA, rootB)) {
            for (String sub : List.of("data", "index", "screenshots", "logs")) {
                Files.createDirectories(root.resolve(sub));
            }
        }
        try (LocalStore storeA = LocalStore.open(rootA.resolve("data/eqparts.sqlite"));
             LocalStore storeB = LocalStore.open(rootB.resolve("data/eqparts.sqlite"))) {
            SqliteThreadRepository repoA = new SqliteThreadRepository(storeA);
            SqliteThreadRepository repoB = new SqliteThreadRepository(storeB);
            repoA.createThread("TH-A", "WO-A", "EQ-A", AgentMode.PLAN);
            repoA.appendEvent("TH-A", "TURN_STARTED", "机器 A 第 1 轮");
            new IdempotencyStore(storeA).putIfAbsent("k-A", "WO-A", "0088005", "DRAFT-A-v1");
            repoB.createThread("TH-B", "WO-B", "EQ-B", AgentMode.PLAN);

            // 互不可见。
            assertAll(
                    () -> assertNull(repoB.loadThread("TH-A"), "机器 B 看不到机器 A 的线程"),
                    () -> assertNull(repoA.loadThread("TH-B"), "机器 A 看不到机器 B 的线程"),
                    () -> assertTrue(new IdempotencyStore(storeB).find("k-A").isEmpty(),
                            "幂等键互不可见"),
                    () -> assertNotNull(repoA.loadThread("TH-A")),
                    () -> assertNotNull(repoB.loadThread("TH-B")));

            // 迁移隔离：升 A 的库不影响 B 的版本。
            Path logDir = rootA.resolve("logs");
            SchemaMigrator.upgrade(rootA.resolve("data/eqparts.sqlite"), logDir);
            assertAll(
                    () -> assertEquals(2, SchemaMigrator.readVersion(
                            rootA.resolve("data/eqparts.sqlite"))),
                    () -> assertEquals(2, SchemaMigrator.readVersion(
                            rootB.resolve("data/eqparts.sqlite")),
                            "B 库经 LocalStore 建表亦为 v2（推断），迁移只动 A 的日志与版本表"),
                    () -> assertNotNull(repoB.loadThread("TH-B"), "B 数据不受 A 迁移影响"));
        }
    }

    @Test
    @DisplayName("备份兼容（读旧写新）：v1 格式备份被当前版本读取恢复，缺表按 0 行不报错")
    void v1BackupReadableByCurrentVersion() throws Exception {
        // v1 格式备份：schemaVersion=1，只有 v1 六表中的三表（无版本链/补发队列键）。
        Path backup = tmp.resolve("v1-backup.json");
        Files.writeString(backup, """
                {"spec":"eqparts-backup/v1","schemaVersion":1,"createdAt":"t",
                 "tables":{
                   "threads":[{"thread_id":"TH-V1B","wo_no":"WO-V1B","asset_no":"EQ-V1B",
                     "status":"IDLE","mode":"PLAN","created_at":"t","updated_at":"t"}],
                   "events":[{"seq":1,"thread_id":"TH-V1B","type":"TURN_STARTED",
                     "payload":"第 1 轮","at":"t"}],
                   "idempotency_keys":[{"idem_key":"k-v1b","wo_no":"WO-V1B","sku":"0088005",
                     "batch_key":"DRAFT-V1B-v1","receipt_no":null,"state":"PENDING",
                     "created_at":"t","updated_at":"t"}]
                 }}
                """, StandardCharsets.UTF_8);

        try (LocalStore store = LocalStore.open(tmp.resolve("compat.sqlite"))) {
            BackupManager.Manifest manifest = BackupManager.restore(backup, store);
            assertAll(
                    () -> assertEquals(1, manifest.schemaVersion(), "旧备份版本号原样读入"),
                    () -> assertEquals(1, manifest.tableCounts().get("threads")),
                    () -> assertEquals(1, manifest.tableCounts().get("events")),
                    () -> assertEquals(1, manifest.tableCounts().get("idempotency_keys")),
                    () -> assertEquals(0, manifest.tableCounts().get("draft_versions"),
                            "v1 备份无版本链 → 恢复 0 行不报错"),
                    () -> assertEquals(0, manifest.tableCounts().get("pending_writeback")));

            SqliteThreadRepository repo = new SqliteThreadRepository(store);
            assertNotNull(repo.loadThread("TH-V1B"), "v1 备份的线程恢复");
            // 写新：恢复后当前版本照常追加。
            repo.appendEvent("TH-V1B", "QUESTION_ASKED", "恢复后追问");
            assertTrue(repo.events("TH-V1B").size() >= 2);
        }
    }
}