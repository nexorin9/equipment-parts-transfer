package io.hospital.eqparts.audit;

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
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;

/**
 * schema 版本迁移链（Task 41，audit v4）：程序会升级、数据不能丢。
 *
 * <p>版本号与迁移脚本链：v1 → v2 逐步迁移，每一步迁移有独立单测
 * （从上一版本备份升级）。迁移**事务化**：失败即回滚该步，旧库保持可读
 * 且版本号不变，不出现半迁移状态。**迁移日志落 round 根 logs/ 下**
 * （logDir 参数由部署方给，不进项目子目录）。
 *
 * <p>版本判定：schema_version 表存在 → 读它；不存在 → 按表存在性推断
 * （有 pending_writeback → v2，否则 v1）。新库由 LocalStore.createSchema
 * 建全表现状，迁移链对已是最新的库幂等（CREATE IF NOT EXISTS + 版本写当前）。
 */
public final class SchemaMigrator {

    private static final DateTimeFormatter STAMP =
            DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss");

    /** 一步迁移。 */
    public interface Migration {
        int fromVersion();

        int toVersion();

        String description();

        /** 在给定连接上执行 DDL/DML（调用方已关自动提交，失败会回滚）。 */
        void migrate(Connection conn) throws SQLException;
    }

    /** 迁移报告。 */
    public record MigrationReport(
            int fromVersion,
            int toVersion,
            List<String> steps,
            List<String> logLines,
            boolean rolledBack,
            String rollbackReason,
            Path logFile) {
    }

    private SchemaMigrator() {
    }

    /** v1 → v2：增 draft_versions（Task 27 版本链）+ pending_writeback（Task 39 补发队列）。 */
    public static Migration v1ToV2() {
        return new Migration() {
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
                return "v1→v2：增 draft_versions + pending_writeback 表";
            }

            @Override
            public void migrate(Connection conn) throws SQLException {
                try (Statement st = conn.createStatement()) {
                    st.execute("""
                            CREATE TABLE IF NOT EXISTS draft_versions (
                                thread_id TEXT NOT NULL,
                                version INTEGER NOT NULL,
                                draft_json TEXT NOT NULL,
                                saved_at TEXT NOT NULL,
                                invalidated INTEGER NOT NULL DEFAULT 0,
                                PRIMARY KEY (thread_id, version))
                            """);
                    st.execute("""
                            CREATE TABLE IF NOT EXISTS pending_writeback (
                                idem_key TEXT PRIMARY KEY,
                                wo_no TEXT NOT NULL,
                                sku TEXT NOT NULL,
                                batch_key TEXT NOT NULL,
                                request_body TEXT NOT NULL,
                                attempts INTEGER NOT NULL DEFAULT 0,
                                last_error TEXT,
                                created_at TEXT NOT NULL,
                                updated_at TEXT NOT NULL)
                            """);
                }
            }
        };
    }

    /** 默认迁移链（逐步升级）。 */
    public static List<Migration> chain() {
        return List.of(v1ToV2());
    }

    /**
     * 逐级升级一个库文件。每步独立事务：setAutoCommit(false) → 成功 commit +
     * 写版本号；失败 rollback 该步并停止（旧库保持可读、版本号停在失败前）。
     * 迁移日志落 logDir（round 根 logs/）。
     */
    public static MigrationReport upgrade(Path dbFile, Path logDir) throws IOException {
        return upgrade(dbFile, logDir, chain());
    }

    public static MigrationReport upgrade(Path dbFile, Path logDir,
                                          List<Migration> chain) throws IOException {
        List<String> logLines = new ArrayList<>();
        List<String> steps = new ArrayList<>();
        int from = -1;
        int version = -1;
        boolean rolledBack = false;
        String rollbackReason = null;
        try {
            from = readVersion(dbFile);
            version = from;
            logLines.add("[schema-migration] 库 " + dbFile + " 当前版本 v" + from
                    + "，目标链 " + chain.size() + " 步");
            for (Migration m : chain) {
                if (m.fromVersion() != version) {
                    logLines.add("[schema-migration] 跳过：步 " + m.description()
                            + " 需要 v" + m.fromVersion() + "，当前 v" + version);
                    continue;
                }
                logLines.add("[schema-migration] 开始 " + m.description());
                try (Connection conn = DriverManager.getConnection(
                        "jdbc:sqlite:" + dbFile.toAbsolutePath())) {
                    boolean auto = conn.getAutoCommit();
                    conn.setAutoCommit(false);
                    try {
                        m.migrate(conn);
                        writeVersion(conn, m.toVersion());
                        conn.commit();
                        logLines.add("[schema-migration] 完成 " + m.description()
                                + " → v" + m.toVersion());
                    } catch (SQLException e) {
                        conn.rollback();
                        throw e;
                    } finally {
                        conn.setAutoCommit(auto);
                    }
                }
                version = m.toVersion();
                steps.add(m.description());
            }
        } catch (SQLException e) {
            rolledBack = true;
            rollbackReason = e.getMessage();
            logLines.add("[schema-migration] 迁移失败，已回滚该步： " + rollbackReason
                    + "；旧库保持可读，版本号停在 v" + version);
        }
        // 迁移日志落 round 根 logs/ 下（logDir 由部署方给）。
        Files.createDirectories(logDir);
        Path logFile = logDir.resolve("schema-migration-" + STAMP.format(
                LocalDateTime.now()) + ".log");
        Files.write(logFile, logLines, StandardCharsets.UTF_8);
        return new MigrationReport(from, version, List.copyOf(steps),
                List.copyOf(logLines), rolledBack, rollbackReason, logFile);
    }

    /** 读库的 schema 版本（schema_version 表优先；否则按表存在性推断）。 */
    public static int readVersion(Path dbFile) throws IOException {
        try (Connection conn = DriverManager.getConnection(
                "jdbc:sqlite:" + dbFile.toAbsolutePath())) {
            if (tableExists(conn, "schema_version")) {
                try (PreparedStatement ps = conn.prepareStatement(
                        "SELECT version FROM schema_version WHERE id=1");
                     ResultSet rs = ps.executeQuery()) {
                    if (rs.next()) {
                        return rs.getInt(1);
                    }
                }
            }
            return tableExists(conn, "pending_writeback") ? 2 : 1;
        } catch (SQLException e) {
            throw new IOException("读库版本失败：" + e.getMessage(), e);
        }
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

    private static void writeVersion(Connection conn, int version) throws SQLException {
        try (Statement st = conn.createStatement()) {
            st.execute("CREATE TABLE IF NOT EXISTS schema_version ("
                    + "id INTEGER PRIMARY KEY, version INTEGER NOT NULL)");
        }
        try (PreparedStatement ps = conn.prepareStatement(
                "INSERT OR REPLACE INTO schema_version(id, version) VALUES(1,?)")) {
            ps.setInt(1, version);
            ps.executeUpdate();
        }
    }
}