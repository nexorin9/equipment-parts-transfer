package io.hospital.eqparts.audit;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 备份导出与恢复演练（Task 40，audit v3）。
 *
 * <p>整库导出为**带 schema 版本号**的备份文件（JSON）：线程 / 幂等键 / 事件账 /
 * 草稿 / 草稿版本链 / 补发队列 / 审计链 / 工具调用账。恢复演练：从备份恢复出
 * 完整线程与幂等键表，**同幂等键重投仍返回同一回执号**（对端只生成一张单）。
 *
 * <p>纪律：备份与恢复只动数据目录的库与备份文件——**不触碰 tests/gold 与
 * reports 下的证据文件**。schemaVersion 低于当前版本 → Task 41 迁移链升级
 * （读旧写新）。
 */
public final class BackupManager {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final DateTimeFormatter STAMP =
            DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");

    /** 备份清单。 */
    public record Manifest(
            int schemaVersion,
            String backupFile,
            long bytes,
            Map<String, Integer> tableCounts,
            String createdAt) {
    }

    private BackupManager() {
    }

    /** 整库导出（JSON 备份文件，带 schema 版本号）。返回清单。 */
    public static Manifest export(LocalStore source, Path destFile) throws IOException {
        Map<String, Integer> counts = new LinkedHashMap<>();
        ObjectNode root = MAPPER.createObjectNode();
        root.put("spec", "eqparts-backup/v1");
        root.put("schemaVersion", LocalStore.SCHEMA_VERSION);
        root.put("createdAt", LocalDateTime.now().format(STAMP));
        ObjectNode tables = root.putObject("tables");

        counts.put("threads", dumpTable(source, tables, "threads",
                new String[]{"thread_id", "wo_no", "asset_no", "status", "mode",
                        "created_at", "updated_at"}));
        counts.put("events", dumpTable(source, tables, "events",
                new String[]{"seq", "thread_id", "type", "payload", "at"}));
        counts.put("idempotency_keys", dumpTable(source, tables, "idempotency_keys",
                new String[]{"idem_key", "wo_no", "sku", "batch_key", "receipt_no",
                        "state", "created_at", "updated_at"}));
        counts.put("drafts", dumpTable(source, tables, "drafts",
                new String[]{"thread_id", "draft_no", "version", "draft_json", "saved_at"}));
        counts.put("draft_versions", dumpTable(source, tables, "draft_versions",
                new String[]{"thread_id", "version", "draft_json", "saved_at", "invalidated"}));
        counts.put("pending_writeback", dumpTable(source, tables, "pending_writeback",
                new String[]{"idem_key", "wo_no", "sku", "batch_key", "request_body",
                        "attempts", "last_error", "created_at", "updated_at"}));
        counts.put("audit_chain", dumpTable(source, tables, "audit_chain",
                new String[]{"thread_id", "seq", "entry_hash", "prev_hash", "at"}));
        counts.put("tool_calls", dumpTable(source, tables, "tool_calls",
                new String[]{"id", "thread_id", "tool_name", "args_json", "outcome",
                        "detail", "at"}));

        if (destFile.getParent() != null) {
            Files.createDirectories(destFile.getParent());
        }
        Files.writeString(destFile,
                MAPPER.writerWithDefaultPrettyPrinter().writeValueAsString(root),
                StandardCharsets.UTF_8);
        return new Manifest(LocalStore.SCHEMA_VERSION, destFile.toString(),
                Files.size(destFile), counts, LocalDateTime.now().format(STAMP));
    }

    private static int dumpTable(LocalStore source, ObjectNode tables, String table,
                                 String[] columns) throws IOException {
        ArrayNode rows = tables.putArray(table);
        int count = source.readCallable(() -> {
            int n = 0;
            try (PreparedStatement ps = source.readConnection().prepareStatement(
                    "SELECT " + String.join(",", columns) + " FROM " + table);
                 ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    ObjectNode row = rows.addObject();
                    for (String col : columns) {
                        Object value = rs.getObject(col);
                        if (value == null) {
                            row.putNull(col);
                        } else if (value instanceof Number num) {
                            row.put(col, num.doubleValue() == Math.rint(num.doubleValue())
                                    ? num.longValue() : num.doubleValue());
                        } else {
                            row.put(col, String.valueOf(value));
                        }
                    }
                    n++;
                }
            } catch (SQLException e) {
                throw new RuntimeException(e);
            }
            return n;
        });
        return count;
    }

    /**
     * 恢复演练：从备份文件恢复整库到目标存储（INSERT OR REPLACE，幂等可重跑）。
     * 恢复后同幂等键重投仍返回同一回执号（幂等键表完整恢复）。
     *
     * @return 恢复清单（schema 版本 + 各表条数）
     */
    public static Manifest restore(Path backupFile, LocalStore target) throws IOException {
        ObjectNode root = (ObjectNode) MAPPER.readTree(
                Files.readString(backupFile, StandardCharsets.UTF_8));
        int schemaVersion = root.path("schemaVersion").asInt(LocalStore.SCHEMA_VERSION);
        // 读取已有 tables 节点（putObject 会替换成空对象——恢复就全空了）。
        com.fasterxml.jackson.databind.JsonNode tablesNode = root.get("tables");
        ObjectNode tables = tablesNode instanceof ObjectNode on ? on : root.putObject("tables");

        Map<String, Integer> counts = new LinkedHashMap<>();
        counts.put("threads", restoreTable(target, "threads", tables.get("threads"),
                new String[]{"thread_id", "wo_no", "asset_no", "status", "mode",
                        "created_at", "updated_at"}));
        counts.put("events", restoreTable(target, "events", tables.get("events"),
                new String[]{"seq", "thread_id", "type", "payload", "at"}));
        counts.put("idempotency_keys", restoreTable(target, "idempotency_keys",
                tables.get("idempotency_keys"),
                new String[]{"idem_key", "wo_no", "sku", "batch_key", "receipt_no",
                        "state", "created_at", "updated_at"}));
        counts.put("drafts", restoreTable(target, "drafts", tables.get("drafts"),
                new String[]{"thread_id", "draft_no", "version", "draft_json", "saved_at"}));
        counts.put("draft_versions", restoreTable(target, "draft_versions",
                tables.get("draft_versions"),
                new String[]{"thread_id", "version", "draft_json", "saved_at", "invalidated"}));
        counts.put("pending_writeback", restoreTable(target, "pending_writeback",
                tables.get("pending_writeback"),
                new String[]{"idem_key", "wo_no", "sku", "batch_key", "request_body",
                        "attempts", "last_error", "created_at", "updated_at"}));
        counts.put("audit_chain", restoreTable(target, "audit_chain", tables.get("audit_chain"),
                new String[]{"thread_id", "seq", "entry_hash", "prev_hash", "at"}));
        return new Manifest(schemaVersion, backupFile.toString(),
                Files.size(backupFile), counts, LocalDateTime.now().format(STAMP));
    }

    /**
     * 单表恢复：INSERT OR REPLACE（幂等可重跑）；显式 seq/id 列原样恢复
     * （事件账与审计链的 seq 保持，链不断）。
     */
    private static int restoreTable(LocalStore target, String table,
                                    com.fasterxml.jackson.databind.JsonNode rows,
                                    String[] columns) {
        if (rows == null || !rows.isArray()) {
            return 0;
        }
        return target.writeCallable(() -> {
            int n = 0;
            String placeholders = String.join(",",
                    java.util.Collections.nCopies(columns.length, "?"));
            String sql = "INSERT OR REPLACE INTO " + table + "(" + String.join(",", columns)
                    + ") VALUES(" + placeholders + ")";
            try (PreparedStatement ps = target.writeConnection().prepareStatement(sql)) {
                for (com.fasterxml.jackson.databind.JsonNode row : rows) {
                    for (int i = 0; i < columns.length; i++) {
                        com.fasterxml.jackson.databind.JsonNode v = row.get(columns[i]);
                        if (v == null || v.isNull()) {
                            ps.setNull(i + 1, java.sql.Types.NULL);
                        } else if (v.isNumber()) {
                            ps.setLong(i + 1, v.asLong());
                        } else {
                            ps.setString(i + 1, v.asText());
                        }
                    }
                    ps.addBatch();
                    n++;
                }
                ps.executeBatch();
            } catch (SQLException e) {
                throw new RuntimeException(e);
            }
            return n;
        });
    }
}