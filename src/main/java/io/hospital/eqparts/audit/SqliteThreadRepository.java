package io.hospital.eqparts.audit;

import io.hospital.eqparts.agent.AgentThreadRecord;
import io.hospital.eqparts.agent.EventRecord;
import io.hospital.eqparts.domain.AgentMode;
import io.hospital.eqparts.domain.ThreadStatus;

import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;

/**
 * ThreadRepository 的 SQLite 实现（Task 9）：线程状态 CAS 迁移 + append-only 事件账。
 *
 * <p>与 {@link InMemoryThreadRepository} 落同一契约 —— AgentLoop 不感知存储后端，
 * 进程重启后状态全部由本实现重建（spec.md §11：resume 可跑在任意节点）。
 */
public final class SqliteThreadRepository implements ThreadRepository {

    private static final DateTimeFormatter STAMP = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");

    private final LocalStore store;

    public SqliteThreadRepository(LocalStore store) {
        this.store = store;
    }

    @Override
    public AgentThreadRecord createThread(String threadId, String woNo, String assetNo, AgentMode mode) {
        String now = LocalDateTime.now().format(STAMP);
        store.writeCallable(() -> {
            try (PreparedStatement ps = store.writeConnection().prepareStatement(
                    "INSERT INTO threads(thread_id, wo_no, asset_no, status, mode, created_at, updated_at) "
                            + "VALUES(?,?,?,?,?,?,?)")) {
                ps.setString(1, threadId);
                ps.setString(2, woNo);
                ps.setString(3, assetNo);
                ps.setString(4, ThreadStatus.IDLE.name());
                ps.setString(5, mode.name());
                ps.setString(6, now);
                ps.setString(7, now);
                ps.executeUpdate();
                return null;
            } catch (SQLException e) {
                throw new RuntimeException("线程已存在或写入失败：" + threadId, e);
            }
        });
        appendEvent(threadId, "THREAD_CREATED", "工单 " + woNo + " / 资产 " + assetNo + " / 模式 " + mode.zh());
        return loadThread(threadId);
    }

    @Override
    public AgentThreadRecord loadThread(String threadId) {
        return store.readCallable(() -> {
            try (PreparedStatement ps = store.readConnection().prepareStatement(
                    "SELECT t.thread_id, t.wo_no, t.asset_no, t.status, t.mode, t.created_at, t.updated_at, "
                            + "d.draft_json FROM threads t LEFT JOIN drafts d ON d.thread_id = t.thread_id "
                            + "WHERE t.thread_id = ?")) {
                ps.setString(1, threadId);
                try (ResultSet rs = ps.executeQuery()) {
                    if (!rs.next()) {
                        return null;
                    }
                    return new AgentThreadRecord(
                            rs.getString(1), rs.getString(2), rs.getString(3),
                            ThreadStatus.valueOf(rs.getString(4)), AgentMode.valueOf(rs.getString(5)),
                            rs.getString(8) == null ? null : rs.getString(8),
                            rs.getString(6), rs.getString(7));
                }
            } catch (SQLException e) {
                throw new RuntimeException(e);
            }
        });
    }

    @Override
    public List<AgentThreadRecord> listThreads() {
        return store.readCallable(() -> {
            List<AgentThreadRecord> list = new ArrayList<>();
            try (PreparedStatement ps = store.readConnection().prepareStatement(
                    "SELECT t.thread_id, t.wo_no, t.asset_no, t.status, t.mode, t.created_at, t.updated_at, "
                            + "d.draft_json FROM threads t LEFT JOIN drafts d ON d.thread_id = t.thread_id "
                            + "ORDER BY t.created_at")) {
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        list.add(new AgentThreadRecord(
                                rs.getString(1), rs.getString(2), rs.getString(3),
                                ThreadStatus.valueOf(rs.getString(4)), AgentMode.valueOf(rs.getString(5)),
                                rs.getString(8), rs.getString(6), rs.getString(7)));
                    }
                }
            } catch (SQLException e) {
                throw new RuntimeException(e);
            }
            return list;
        });
    }

    @Override
    public boolean updateIfStatus(String threadId, ThreadStatus expect, ThreadStatus next, String draftJson) {
        return store.writeCallable(() -> {
            try {
                // CAS：WHERE status = expect，影响行数 1 才是迁移成功。
                int changed;
                try (PreparedStatement ps = store.writeConnection().prepareStatement(
                        "UPDATE threads SET status = ?, updated_at = ? WHERE thread_id = ? AND status = ?")) {
                    ps.setString(1, next.name());
                    ps.setString(2, LocalDateTime.now().format(STAMP));
                    ps.setString(3, threadId);
                    ps.setString(4, expect.name());
                    changed = ps.executeUpdate();
                }
                if (changed == 0) {
                    return false;
                }
                if (draftJson != null) {
                    upsertDraft(threadId, draftJson);
                }
                return true;
            } catch (SQLException e) {
                throw new RuntimeException(e);
            }
        });
    }

    private void upsertDraft(String threadId, String draftJson) throws SQLException {
        // 版本号：同一线程每次覆盖落草稿 +1（Task 27 版本链的基础）。
        int version = 1;
        try (PreparedStatement ps = store.writeConnection().prepareStatement(
                "SELECT version FROM drafts WHERE thread_id = ?")) {
            ps.setString(1, threadId);
            try (ResultSet rs = ps.executeQuery()) {
                if (rs.next()) {
                    version = rs.getInt(1) + 1;
                }
            }
        }
        try (PreparedStatement ps = store.writeConnection().prepareStatement(
                "INSERT INTO drafts(thread_id, draft_no, version, draft_json, saved_at) "
                        + "VALUES(?,?,?,?,?) "
                        + "ON CONFLICT(thread_id) DO UPDATE SET draft_json = excluded.draft_json, "
                        + "version = excluded.version, saved_at = excluded.saved_at")) {
            ps.setString(1, threadId);
            ps.setString(2, "DRAFT-" + threadId);
            ps.setInt(3, version);
            ps.setString(4, draftJson);
            ps.setString(5, LocalDateTime.now().format(STAMP));
            ps.executeUpdate();
        }
    }

    @Override
    public void setMode(String threadId, AgentMode mode) {
        store.write(() -> {
            try (PreparedStatement ps = store.writeConnection().prepareStatement(
                    "UPDATE threads SET mode = ?, updated_at = ? WHERE thread_id = ?")) {
                ps.setString(1, mode.name());
                ps.setString(2, LocalDateTime.now().format(STAMP));
                ps.setString(3, threadId);
                ps.executeUpdate();
            } catch (SQLException e) {
                throw new RuntimeException(e);
            }
        });
    }

    @Override
    public long appendEvent(String threadId, String type, String payload) {
        return store.appendEventWithAudit(threadId, type, payload,
                LocalDateTime.now().format(STAMP));
    }

    @Override
    public List<EventRecord> events(String threadId) {
        return eventsFrom(threadId, 0);
    }

    @Override
    public List<EventRecord> eventsFrom(String threadId, long afterSeq) {
        return store.readCallable(() -> {
            List<EventRecord> list = new ArrayList<>();
            try (PreparedStatement ps = store.readConnection().prepareStatement(
                    "SELECT thread_id, seq, type, payload, at FROM events "
                            + "WHERE thread_id = ? AND seq > ? ORDER BY seq")) {
                ps.setString(1, threadId);
                ps.setLong(2, afterSeq);
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        list.add(new EventRecord(rs.getString(1), rs.getLong(2),
                                rs.getString(3), rs.getString(4), rs.getString(5)));
                    }
                }
            } catch (SQLException e) {
                throw new RuntimeException(e);
            }
            return list;
        });
    }

    @Override
    public int trimEvents(String threadId, java.util.Collection<Long> deleteSeqs) {
        // 物理删除 + 审计链重建（Task 40）；裁剪记录由调用方留 THREAD_TRIMMED。
        return store.trimEvents(threadId, deleteSeqs);
    }

    /** 工具调用账：调用先于结果落盘（outcome = CALL / RESULT / FAILED）。 */
    public void recordToolCall(String threadId, String toolName, String argsJson,
                               String outcome, String detail) {
        store.write(() -> {
            try (PreparedStatement ps = store.writeConnection().prepareStatement(
                    "INSERT INTO tool_calls(thread_id, tool_name, args_json, outcome, detail, at) "
                            + "VALUES(?,?,?,?,?,?)")) {
                ps.setString(1, threadId);
                ps.setString(2, toolName);
                ps.setString(3, argsJson);
                ps.setString(4, outcome);
                ps.setString(5, detail);
                ps.setString(6, LocalDateTime.now().format(STAMP));
                ps.executeUpdate();
            } catch (SQLException e) {
                throw new RuntimeException(e);
            }
        });
    }

    // ------------------------------------------------------------------
    // 草稿版本链（Task 27）：历史版本不覆盖、只作废标记；append-only 精神延续到版本表。
    // ------------------------------------------------------------------

    @Override
    public int nextDraftVersion(String threadId) {
        return store.readCallable(() -> {
            try (PreparedStatement ps = store.readConnection().prepareStatement(
                    "SELECT COALESCE(MAX(version), 0) + 1 FROM draft_versions WHERE thread_id = ?")) {
                ps.setString(1, threadId);
                try (ResultSet rs = ps.executeQuery()) {
                    return rs.next() ? rs.getInt(1) : 1;
                }
            } catch (SQLException e) {
                throw new RuntimeException(e);
            }
        });
    }

    @Override
    public void saveDraftVersion(String threadId, int version, String draftJson) {
        store.write(() -> {
            try (PreparedStatement ps = store.writeConnection().prepareStatement(
                    "INSERT INTO draft_versions(thread_id, version, draft_json, saved_at, invalidated) "
                            + "VALUES(?,?,?,?,0)")) {
                ps.setString(1, threadId);
                ps.setInt(2, version);
                ps.setString(3, draftJson);
                ps.setString(4, LocalDateTime.now().format(STAMP));
                ps.executeUpdate();
            } catch (SQLException e) {
                throw new RuntimeException(e);
            }
        });
    }

    @Override
    public void invalidateDraftVersion(String threadId, int version) {
        store.write(() -> {
            try (PreparedStatement ps = store.writeConnection().prepareStatement(
                    "UPDATE draft_versions SET invalidated = 1 WHERE thread_id = ? AND version = ?")) {
                ps.setString(1, threadId);
                ps.setInt(2, version);
                ps.executeUpdate();
            } catch (SQLException e) {
                throw new RuntimeException(e);
            }
        });
    }

    @Override
    public List<DraftVersion> listDraftVersions(String threadId) {
        return store.readCallable(() -> {
            List<DraftVersion> list = new ArrayList<>();
            try (PreparedStatement ps = store.readConnection().prepareStatement(
                    "SELECT version, draft_json, saved_at, invalidated FROM draft_versions "
                            + "WHERE thread_id = ? ORDER BY version")) {
                ps.setString(1, threadId);
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        list.add(new DraftVersion(rs.getInt(1), rs.getString(2), rs.getString(3),
                                rs.getInt(4) == 1));
                    }
                }
            } catch (SQLException e) {
                throw new RuntimeException(e);
            }
            return list;
        });
    }

    @Override
    public DraftVersion loadDraftVersion(String threadId, int version) {
        return store.readCallable(() -> {
            try (PreparedStatement ps = store.readConnection().prepareStatement(
                    "SELECT version, draft_json, saved_at, invalidated FROM draft_versions "
                            + "WHERE thread_id = ? AND version = ?")) {
                ps.setString(1, threadId);
                ps.setInt(2, version);
                try (ResultSet rs = ps.executeQuery()) {
                    if (!rs.next()) {
                        return null;
                    }
                    return new DraftVersion(rs.getInt(1), rs.getString(2), rs.getString(3),
                            rs.getInt(4) == 1);
                }
            } catch (SQLException e) {
                throw new RuntimeException(e);
            }
        });
    }

    public List<String> toolCallLog(String threadId) {
        return store.readCallable(() -> {
            List<String> list = new ArrayList<>();
            try (PreparedStatement ps = store.readConnection().prepareStatement(
                    "SELECT tool_name || ' · ' || outcome || CASE WHEN detail IS NULL THEN '' "
                            + "ELSE ' · ' || detail END || ' · ' || at "
                            + "FROM tool_calls WHERE thread_id = ? ORDER BY id")) {
                ps.setString(1, threadId);
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        list.add(rs.getString(1));
                    }
                }
            } catch (SQLException e) {
                throw new RuntimeException(e);
            }
            return list;
        });
    }
}