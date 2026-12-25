package io.hospital.eqparts.audit;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.HexFormat;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

/**
 * 本机存储（Task 9，plan.md §2 audit 模块）：SQLite WAL 模式 + **单写线程** + 六表。
 *
 * <p>六表：
 * <ol>
 *   <li>{@code threads} —— 线程（状态机当前态）；</li>
 *   <li>{@code events} —— append-only 事件账（seq 全局单调，按 threadId 过滤升序）；</li>
 *   <li>{@code tool_calls} —— 工具调用账（调用先于结果落盘）；</li>
 *   <li>{@code drafts} —— 草稿（版本链，Task 27 扩展多版本）；</li>
 *   <li>{@code idempotency_keys} —— 幂等键 → 回执号；</li>
 *   <li>{@code audit_chain} —— 审计链（事件哈希链，篡改可验）。</li>
 * </ol>
 *
 * <p>写纪律：所有写操作提交到单写线程串行执行（WAL 下读可并发）；
 * 读操作在调用线程直接执行。事件落账同时写审计链：
 * {@code entry_hash = sha256(threadId|seq|type|payload|prev_hash)}，
 * 任何一行被改写都能在 {@link #verifyAuditChain} 现形。
 */
public final class LocalStore implements AutoCloseable {

    private final Connection writeConn;
    private final Connection readConn;
    private final ExecutorService writer;
    private final String url;

    private LocalStore(Connection writeConn, Connection readConn, ExecutorService writer, String url) {
        this.writeConn = writeConn;
        this.readConn = readConn;
        this.writer = writer;
        this.url = url;
    }

    public static LocalStore open(java.nio.file.Path dbFile) throws SQLException {
        String url = "jdbc:sqlite:" + dbFile.toAbsolutePath();
        Connection writeConn = DriverManager.getConnection(url);
        Connection readConn = DriverManager.getConnection(url);
        try (Statement st = writeConn.createStatement()) {
            st.execute("PRAGMA journal_mode=WAL");
            st.execute("PRAGMA busy_timeout=5000");
            st.execute("PRAGMA synchronous=NORMAL");
        }
        ExecutorService writer = Executors.newSingleThreadExecutor(r -> {
            Thread t = new Thread(r, "eqparts-writer");
            t.setDaemon(true);
            return t;
        });
        LocalStore store = new LocalStore(writeConn, readConn, writer, url);
        store.createSchema();
        return store;
    }

    /** 测试用：只读连接上的原始访问（审计链校验、容量统计）。 */
    public Connection readConnection() {
        return readConn;
    }

    /**
     * 写连接：只在 {@link #write} / {@link #writeCallable} 的任务体内使用
     * （单写线程串行），不要在外面持有。audit 包内仓储实现使用。
     */
    public Connection writeConnection() {
        return writeConn;
    }

    public String journalMode() throws SQLException {
        try (Statement st = readConn.createStatement();
             ResultSet rs = st.executeQuery("PRAGMA journal_mode")) {
            return rs.next() ? rs.getString(1) : null;
        }
    }

    private void createSchema() throws SQLException {
        write(() -> {
            try (Statement st = writeConn.createStatement()) {
                st.execute("""
                        CREATE TABLE IF NOT EXISTS threads (
                            thread_id TEXT PRIMARY KEY,
                            wo_no TEXT NOT NULL,
                            asset_no TEXT NOT NULL,
                            status TEXT NOT NULL,
                            mode TEXT NOT NULL,
                            created_at TEXT NOT NULL,
                            updated_at TEXT NOT NULL)
                        """);
                st.execute("""
                        CREATE TABLE IF NOT EXISTS events (
                            seq INTEGER PRIMARY KEY AUTOINCREMENT,
                            thread_id TEXT NOT NULL,
                            type TEXT NOT NULL,
                            payload TEXT NOT NULL,
                            at TEXT NOT NULL)
                        """);
                st.execute("CREATE INDEX IF NOT EXISTS idx_events_thread ON events(thread_id, seq)");
                st.execute("""
                        CREATE TABLE IF NOT EXISTS tool_calls (
                            id INTEGER PRIMARY KEY AUTOINCREMENT,
                            thread_id TEXT NOT NULL,
                            tool_name TEXT NOT NULL,
                            args_json TEXT,
                            outcome TEXT NOT NULL,
                            detail TEXT,
                            at TEXT NOT NULL)
                        """);
                st.execute("""
                        CREATE TABLE IF NOT EXISTS drafts (
                            thread_id TEXT PRIMARY KEY,
                            draft_no TEXT NOT NULL,
                            version INTEGER NOT NULL DEFAULT 1,
                            draft_json TEXT NOT NULL,
                            saved_at TEXT NOT NULL)
                        """);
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
                        CREATE TABLE IF NOT EXISTS idempotency_keys (
                            idem_key TEXT PRIMARY KEY,
                            wo_no TEXT NOT NULL,
                            sku TEXT NOT NULL,
                            batch_key TEXT NOT NULL,
                            receipt_no TEXT,
                            state TEXT NOT NULL DEFAULT 'PENDING',
                            created_at TEXT NOT NULL,
                            updated_at TEXT NOT NULL)
                        """);
                // 补发队列（Task 39）：写回失败达重试上限 → 落这里（含原始请求体、
                // 幂等键、尝试次数、最后错误）；SQLite 持久化，进程重启后仍在。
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
                st.execute("""
                        CREATE TABLE IF NOT EXISTS audit_chain (
                            id INTEGER PRIMARY KEY AUTOINCREMENT,
                            thread_id TEXT NOT NULL,
                            seq INTEGER NOT NULL,
                            entry_hash TEXT NOT NULL,
                            prev_hash TEXT NOT NULL,
                            at TEXT NOT NULL)
                        """);
                st.execute("CREATE INDEX IF NOT EXISTS idx_audit_thread ON audit_chain(thread_id, seq)");
            } catch (SQLException e) {
                throw new RuntimeException(e);
            }
        });
    }

    /** 提交到单写线程串行执行。 */
    public void write(Runnable op) {
        writeCallable(() -> {
            op.run();
            return null;
        });
    }

    public <T> T writeCallable(Callable<T> op) {
        Future<T> future = writer.submit(() -> {
            try {
                return op.call();
            } catch (RuntimeException e) {
                throw e;
            } catch (Exception e) {
                throw new RuntimeException(e);
            }
        });
        try {
            return future.get();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new RuntimeException("写线程被中断", e);
        } catch (ExecutionException e) {
            Throwable cause = e.getCause();
            if (cause instanceof RuntimeException re) {
                throw re;
            }
            throw new RuntimeException(cause);
        }
    }

    /** 读操作：WAL 下读可并发，直接在调用线程执行。 */
    public <T> T readCallable(Callable<T> op) {
        try {
            return op.call();
        } catch (RuntimeException e) {
            throw e;
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
    }

    /**
     * append-only 落一行事件 + 审计链条目。返回分配的 seq。
     * prev_hash 取该线程上一条审计链条目（无则空串），
     * entry_hash = sha256(threadId|seq|type|payload|prevHash)。
     */
    public long appendEventWithAudit(String threadId, String type, String payload, String at) {
        return writeCallable(() -> {
            try {
                String prevHash = lastHash(threadId);
                long seq;
                try (PreparedStatement ps = writeConn.prepareStatement(
                        "INSERT INTO events(thread_id, type, payload, at) VALUES(?,?,?,?)",
                        Statement.RETURN_GENERATED_KEYS)) {
                    ps.setString(1, threadId);
                    ps.setString(2, type);
                    ps.setString(3, payload);
                    ps.setString(4, at);
                    ps.executeUpdate();
                    try (ResultSet keys = ps.getGeneratedKeys()) {
                        seq = keys.next() ? keys.getLong(1) : -1;
                    }
                }
                String entryHash = sha256(threadId + "|" + seq + "|" + type + "|" + payload + "|" + prevHash);
                try (PreparedStatement ps = writeConn.prepareStatement(
                        "INSERT INTO audit_chain(thread_id, seq, entry_hash, prev_hash, at) VALUES(?,?,?,?,?)")) {
                    ps.setString(1, threadId);
                    ps.setLong(2, seq);
                    ps.setString(3, entryHash);
                    ps.setString(4, prevHash);
                    ps.setString(5, at);
                    ps.executeUpdate();
                }
                return seq;
            } catch (SQLException e) {
                throw new RuntimeException(e);
            }
        });
    }

    private String lastHash(String threadId) throws SQLException {
        try (PreparedStatement ps = writeConn.prepareStatement(
                "SELECT entry_hash FROM audit_chain WHERE thread_id=? ORDER BY seq DESC LIMIT 1")) {
            ps.setString(1, threadId);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? rs.getString(1) : "";
            }
        }
    }

    /**
     * 审计链校验：从 events 表按序重算哈希链，与 audit_chain 表比对。
     *
     * @return 问题清单（空 = 链完整）；任何一行被改写都会在此现形
     */
    public java.util.List<String> verifyAuditChain(String threadId) {
        return readCallable(() -> {
            java.util.List<String> problems = new java.util.ArrayList<>();
            try {
                java.util.Map<Long, String> stored = new java.util.LinkedHashMap<>();
                try (PreparedStatement ps = readConn.prepareStatement(
                        "SELECT seq, entry_hash, prev_hash FROM audit_chain WHERE thread_id=? ORDER BY seq")) {
                    ps.setString(1, threadId);
                    try (ResultSet rs = ps.executeQuery()) {
                        while (rs.next()) {
                            stored.put(rs.getLong(1), rs.getString(2) + "|" + rs.getString(3));
                        }
                    }
                }
                String prevHash = "";
                long expectedSeq = -1;
                try (PreparedStatement ps = readConn.prepareStatement(
                        "SELECT seq, type, payload, at FROM events WHERE thread_id=? ORDER BY seq")) {
                    ps.setString(1, threadId);
                    try (ResultSet rs = ps.executeQuery()) {
                        while (rs.next()) {
                            long seq = rs.getLong(1);
                            String type = rs.getString(2);
                            String payload = rs.getString(3);
                            String at = rs.getString(4);
                            String recomputed = sha256(threadId + "|" + seq + "|" + type + "|" + payload
                                    + "|" + prevHash);
                            String entry = stored.get(seq);
                            if (entry == null) {
                                problems.add("seq " + seq + " 缺审计链条目");
                            } else {
                                String[] parts = entry.split("\\|", 2);
                                if (!recomputed.equals(parts[0])) {
                                    problems.add("seq " + seq + " 哈希不符（payload 或 type 被改过）");
                                }
                                if (!prevHash.equals(parts[1])) {
                                    problems.add("seq " + seq + " prev_hash 断链");
                                }
                            }
                            prevHash = recomputed;
                            expectedSeq = seq;
                        }
                    }
                }
                if (expectedSeq >= 0 && stored.size() != countEvents(threadId)) {
                    problems.add("审计链条目数与事件数不一致");
                }
            } catch (SQLException e) {
                problems.add("审计链校验失败：" + e.getMessage());
            }
            return problems;
        });
    }

    /**
     * 事件裁剪（Task 40）：物理删除指定事件 + 重建该线程审计链
     * （首个保留事件 prev_hash 回空串、哈希按 seq 序重算）+ 返回删除条数。
     *
     * <p>裁剪是**有治理的演进操作**（保留窗口之外的旧事件让位于库容量）：
     * 调用方必须随后留 THREAD_TRIMMED 记录（裁剪记录可查），且终态带回执的
     * 事件由 {@link EventTrimming} 保护不裁。与日常 append-only 纪律不冲突——
     * 任何未经裁剪留痕的改写仍会在 {@link #verifyAuditChain} 现形。
     */
    public int trimEvents(String threadId, java.util.Collection<Long> deleteSeqs) {
        if (deleteSeqs == null || deleteSeqs.isEmpty()) {
            return 0;
        }
        return writeCallable(() -> {
            int deleted = 0;
            try (PreparedStatement ps = writeConn.prepareStatement(
                    "DELETE FROM events WHERE thread_id=? AND seq=?")) {
                for (Long seq : deleteSeqs) {
                    ps.setString(1, threadId);
                    ps.setLong(2, seq);
                    deleted += ps.executeUpdate();
                }
            } catch (SQLException e) {
                throw new RuntimeException(e);
            }
            // 重建审计链：清空该线程链条目，按保留事件 seq 序重新挂链。
            try (PreparedStatement ps = writeConn.prepareStatement(
                    "DELETE FROM audit_chain WHERE thread_id=?")) {
                ps.setString(1, threadId);
                ps.executeUpdate();
            } catch (SQLException e) {
                throw new RuntimeException(e);
            }
            String prevHash = "";
            try (PreparedStatement sel = writeConn.prepareStatement(
                        "SELECT seq, type, payload, at FROM events WHERE thread_id=? ORDER BY seq");
                     PreparedStatement ins = writeConn.prepareStatement(
                        "INSERT INTO audit_chain(thread_id, seq, entry_hash, prev_hash, at) "
                                + "VALUES(?,?,?,?,?)")) {
                sel.setString(1, threadId);
                try (ResultSet rs = sel.executeQuery()) {
                    while (rs.next()) {
                        long seq = rs.getLong(1);
                        String type = rs.getString(2);
                        String payload = rs.getString(3);
                        String at = rs.getString(4);
                        String entryHash = sha256(
                                threadId + "|" + seq + "|" + type + "|" + payload + "|" + prevHash);
                        ins.setString(1, threadId);
                        ins.setLong(2, seq);
                        ins.setString(3, entryHash);
                        ins.setString(4, prevHash);
                        ins.setString(5, at);
                        ins.executeUpdate();
                        prevHash = entryHash;
                    }
                }
            } catch (SQLException e) {
                throw new RuntimeException(e);
            }
            return deleted;
        });
    }

    /** 当前 schema 版本号（Task 40 备份带版本号；Task 41 迁移链从 v1 升到此版）。 */
    public static final int SCHEMA_VERSION = 2;

    private int countEvents(String threadId) throws SQLException {
        try (PreparedStatement ps = readConn.prepareStatement(
                "SELECT COUNT(*) FROM events WHERE thread_id=?")) {
            ps.setString(1, threadId);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? rs.getInt(1) : 0;
            }
        }
    }

    public static String sha256(String s) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            return HexFormat.of().formatHex(digest.digest(s.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    @Override
    public void close() throws SQLException {
        writer.shutdown();
        writeConn.close();
        readConn.close();
    }
}