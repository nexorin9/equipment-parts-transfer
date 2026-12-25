package io.hospital.eqparts.writeback;

import io.hospital.eqparts.audit.LocalStore;

import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

/**
 * pending_writeback 补发队列（Task 39，writeback v4）。
 *
 * <p>写回失败达重试上限 → 落队列（含**原始请求体、幂等键、尝试次数、最后错误**）；
 * 补发按原幂等键重投（命中取回同一回执号，不生成第二张单）。
 * 队列持久化在 SQLite（LocalStore 的 pending_writeback 表），**进程重启后仍在**。
 * 托盘提示待补发条数（{@link #count()} 接 PendingNotifier）。
 */
public final class PendingWritebackStore {

    private static final DateTimeFormatter STAMP =
            DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");

    /** 一条待补发记录。 */
    public record PendingEntry(
            String idemKey,
            String woNo,
            String sku,
            String batchKey,
            String requestBody,
            int attempts,
            String lastError,
            String createdAt,
            String updatedAt) {
    }

    private final LocalStore store;

    public PendingWritebackStore(LocalStore store) {
        this.store = store;
    }

    /** 入队（同键覆盖：重试次数与最后错误更新，请求体保留首次外发版本）。 */
    public PendingEntry put(PendingEntry entry) {
        store.write(() -> {
            String now = LocalDateTime.now().format(STAMP);
            try (PreparedStatement ps = store.writeConnection().prepareStatement(
                    "INSERT INTO pending_writeback(idem_key, wo_no, sku, batch_key, request_body, "
                            + "attempts, last_error, created_at, updated_at) VALUES(?,?,?,?,?,?,?,?,?) "
                            + "ON CONFLICT(idem_key) DO UPDATE SET attempts = excluded.attempts, "
                            + "last_error = excluded.last_error, updated_at = excluded.updated_at")) {
                ps.setString(1, entry.idemKey());
                ps.setString(2, entry.woNo());
                ps.setString(3, entry.sku());
                ps.setString(4, entry.batchKey());
                ps.setString(5, entry.requestBody());
                ps.setInt(6, entry.attempts());
                ps.setString(7, entry.lastError());
                ps.setString(8, entry.createdAt() == null ? now : entry.createdAt());
                ps.setString(9, now);
                ps.executeUpdate();
            } catch (SQLException e) {
                throw new RuntimeException(e);
            }
        });
        return find(entry.idemKey()).orElseThrow();
    }

    /** 补发成功 → 出队。 */
    public void remove(String idemKey) {
        store.write(() -> {
            try (PreparedStatement ps = store.writeConnection().prepareStatement(
                    "DELETE FROM pending_writeback WHERE idem_key = ?")) {
                ps.setString(1, idemKey);
                ps.executeUpdate();
            } catch (SQLException e) {
                throw new RuntimeException(e);
            }
        });
    }

    /** 补发仍失败 → 保留队列，更新尝试次数与最后错误。 */
    public PendingEntry markFailed(String idemKey, String lastError) {
        store.write(() -> {
            String now = LocalDateTime.now().format(STAMP);
            try (PreparedStatement ps = store.writeConnection().prepareStatement(
                    "UPDATE pending_writeback SET attempts = attempts + 1, last_error = ?, "
                            + "updated_at = ? WHERE idem_key = ?")) {
                ps.setString(1, lastError);
                ps.setString(2, now);
                ps.setString(3, idemKey);
                ps.executeUpdate();
            } catch (SQLException e) {
                throw new RuntimeException(e);
            }
        });
        return find(idemKey).orElseThrow();
    }

    public Optional<PendingEntry> find(String idemKey) {
        return store.readCallable(() -> {
            try (PreparedStatement ps = store.readConnection().prepareStatement(
                    "SELECT idem_key, wo_no, sku, batch_key, request_body, attempts, last_error, "
                            + "created_at, updated_at FROM pending_writeback WHERE idem_key = ?")) {
                ps.setString(1, idemKey);
                try (ResultSet rs = ps.executeQuery()) {
                    if (!rs.next()) {
                        return Optional.empty();
                    }
                    return Optional.of(new PendingEntry(
                            rs.getString(1), rs.getString(2), rs.getString(3), rs.getString(4),
                            rs.getString(5), rs.getInt(6), rs.getString(7),
                            rs.getString(8), rs.getString(9)));
                }
            } catch (SQLException e) {
                throw new RuntimeException(e);
            }
        });
    }

    /** 全部待补发（按入队时间升序）。 */
    public List<PendingEntry> list() {
        return store.readCallable(() -> {
            List<PendingEntry> list = new ArrayList<>();
            try (PreparedStatement ps = store.readConnection().prepareStatement(
                    "SELECT idem_key, wo_no, sku, batch_key, request_body, attempts, last_error, "
                            + "created_at, updated_at FROM pending_writeback ORDER BY created_at")) {
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        list.add(new PendingEntry(
                                rs.getString(1), rs.getString(2), rs.getString(3), rs.getString(4),
                                rs.getString(5), rs.getInt(6), rs.getString(7),
                                rs.getString(8), rs.getString(9)));
                    }
                }
            } catch (SQLException e) {
                throw new RuntimeException(e);
            }
            return list;
        });
    }

    /** 待补发条数（托盘提示用）。 */
    public int count() {
        return list().size();
    }
}