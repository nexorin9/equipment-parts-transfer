package io.hospital.eqparts.audit;

import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.Optional;

/**
 * 幂等键表（Task 9，spec.md §5「幂等 / 并发重试」维度）：
 * {@code Idempotency-Key → 回执号} 持久化，同键重投返回同一回执号，
 * 对端只生成一张调拨单。
 *
 * <p>状态机：PENDING（已登记未回执）→ ACCEPTED / REJECTED（拿到对端结果）。
 * 并发完成语义：两个线程同时 complete 同一键，只有第一个 UPDATE 生效，
 * 第二个读回同一回执号 —— 重投不会产生第二张单。
 *
 * <p>队列持久化在 SQLite（LocalStore 的 idempotency_keys 表），
 * 进程重启后仍在（Task 39 的 pending_writeback 补发队列复用本表）。
 */
public final class IdempotencyStore {

    private static final DateTimeFormatter STAMP = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");

    public record Entry(
            String key,
            String woNo,
            String sku,
            String batchKey,
            String receiptNo,
            String state,
            String createdAt,
            String updatedAt) {

        public boolean completed() {
            return receiptNo != null && !receiptNo.isBlank();
        }
    }

    private final LocalStore store;

    public IdempotencyStore(LocalStore store) {
        this.store = store;
    }

    public Optional<Entry> find(String key) {
        return store.readCallable(() -> {
            try (PreparedStatement ps = store.readConnection().prepareStatement(
                    "SELECT idem_key, wo_no, sku, batch_key, receipt_no, state, created_at, updated_at "
                            + "FROM idempotency_keys WHERE idem_key = ?")) {
                ps.setString(1, key);
                try (ResultSet rs = ps.executeQuery()) {
                    if (!rs.next()) {
                        return Optional.<Entry>empty();
                    }
                    return Optional.of(new Entry(
                            rs.getString(1), rs.getString(2), rs.getString(3), rs.getString(4),
                            rs.getString(5), rs.getString(6), rs.getString(7), rs.getString(8)));
                }
            } catch (SQLException e) {
                throw new RuntimeException(e);
            }
        });
    }

    /**
     * 登记幂等键（已存在则原样返回，不覆盖回执）。
     * 写回客户端在**发出请求前**先登记：进程在请求途中挂掉，补发时同键命中。
     */
    public Entry putIfAbsent(String key, String woNo, String sku, String batchKey) {
        requireNonBlank(key, "idemKey");
        requireNonBlank(woNo, "woNo");
        requireNonBlank(sku, "sku");
        requireNonBlank(batchKey, "batchKey");
        return store.writeCallable(() -> {
            Optional<Entry> existing = findQuiet(key);
            if (existing.isPresent()) {
                return existing.get();
            }
            String now = LocalDateTime.now().format(STAMP);
            try (PreparedStatement ps = store.writeConnection().prepareStatement(
                    "INSERT INTO idempotency_keys(idem_key, wo_no, sku, batch_key, receipt_no, state, "
                            + "created_at, updated_at) VALUES(?,?,?,?,NULL,'PENDING',?,?)")) {
                ps.setString(1, key);
                ps.setString(2, woNo);
                ps.setString(3, sku);
                ps.setString(4, batchKey);
                ps.setString(5, now);
                ps.setString(6, now);
                ps.executeUpdate();
            } catch (SQLException e) {
                // 并发登记撞主键：读回先到的那条。
                return findQuiet(key).orElseThrow(() -> new RuntimeException(e));
            }
            return findQuiet(key).orElseThrow();
        });
    }

    /**
     * 完成幂等键：写入回执号与终态。
     * 并发安全：只有仍处于 PENDING 的行会被更新；后到的调用读回同一回执号。
     */
    public Entry complete(String key, String receiptNo, String state) {
        requireNonBlank(key, "idemKey");
        requireNonBlank(receiptNo, "receiptNo");
        requireNonBlank(state, "state");
        return store.writeCallable(() -> {
            try (PreparedStatement ps = store.writeConnection().prepareStatement(
                    "UPDATE idempotency_keys SET receipt_no = ?, state = ?, updated_at = ? "
                            + "WHERE idem_key = ? AND state = 'PENDING'")) {
                ps.setString(1, receiptNo);
                ps.setString(2, state);
                ps.setString(3, LocalDateTime.now().format(STAMP));
                ps.setString(4, key);
                ps.executeUpdate();
            } catch (SQLException e) {
                throw new RuntimeException(e);
            }
            return findQuiet(key).orElseThrow(() -> new IllegalStateException("幂等键不存在：" + key));
        });
    }

    /** 补发队列视图（Task 39）：所有仍 PENDING 的键。 */
    public java.util.List<Entry> pending() {
        return store.readCallable(() -> {
            java.util.List<Entry> list = new java.util.ArrayList<>();
            try (PreparedStatement ps = store.readConnection().prepareStatement(
                    "SELECT idem_key, wo_no, sku, batch_key, receipt_no, state, created_at, updated_at "
                            + "FROM idempotency_keys WHERE state = 'PENDING' ORDER BY created_at")) {
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        list.add(new Entry(
                                rs.getString(1), rs.getString(2), rs.getString(3), rs.getString(4),
                                rs.getString(5), rs.getString(6), rs.getString(7), rs.getString(8)));
                    }
                }
            } catch (SQLException e) {
                throw new RuntimeException(e);
            }
            return list;
        });
    }

    /** 按工单号取全部幂等键（Task 29 审计包导出：与对端对账用）。 */
    public java.util.List<Entry> byWoNo(String woNo) {
        requireNonBlank(woNo, "woNo");
        return store.readCallable(() -> {
            java.util.List<Entry> list = new java.util.ArrayList<>();
            try (PreparedStatement ps = store.readConnection().prepareStatement(
                    "SELECT idem_key, wo_no, sku, batch_key, receipt_no, state, created_at, updated_at "
                            + "FROM idempotency_keys WHERE wo_no = ? ORDER BY created_at")) {
                ps.setString(1, woNo);
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        list.add(new Entry(
                                rs.getString(1), rs.getString(2), rs.getString(3), rs.getString(4),
                                rs.getString(5), rs.getString(6), rs.getString(7), rs.getString(8)));
                    }
                }
            } catch (SQLException e) {
                throw new RuntimeException(e);
            }
            return list;
        });
    }

    private Optional<Entry> findQuiet(String key) {
        try (PreparedStatement ps = store.writeConnection().prepareStatement(
                "SELECT idem_key, wo_no, sku, batch_key, receipt_no, state, created_at, updated_at "
                        + "FROM idempotency_keys WHERE idem_key = ?")) {
            ps.setString(1, key);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) {
                    return Optional.empty();
                }
                return Optional.of(new Entry(
                        rs.getString(1), rs.getString(2), rs.getString(3), rs.getString(4),
                        rs.getString(5), rs.getString(6), rs.getString(7), rs.getString(8)));
            }
        } catch (SQLException e) {
            throw new RuntimeException(e);
        }
    }

    private static void requireNonBlank(String value, String field) {
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException("幂等键登记缺输入：" + field);
        }
    }
}