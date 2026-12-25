package io.hospital.eqparts.writeback;

import io.hospital.eqparts.audit.IdempotencyStore;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 本地与对端对账视图（Task 39，writeback v4）。
 *
 * <p>事后要能对账「本地以为交了，对端收了没有」：按
 * **（woNo, sku, batchKey）** 对齐本地递交记录（幂等键表）与对端回执，
 * 列出三类差异：
 * <ul>
 *   <li>{@code LOCAL_ONLY} —— 本地有、对端无（递交丢了或对端没收到）；</li>
 *   <li>{@code REMOTE_ONLY} —— 对端有、本地无（本地记录缺失或对端多收）；</li>
 *   <li>{@code STATE_MISMATCH} —— 两边都有但状态/回执不一致
 *       （如本地 PENDING 对端已 ACCEPTED、或两边回执号不同）。</li>
 * </ul>
 * 差异可导出 CSV，供与库管、厂商当面核对。
 */
public final class ReconciliationView {

    /** 对端回执（从对端导出/接口拉取）。 */
    public record RemoteReceipt(
            String woNo,
            String sku,
            String batchKey,
            String idemKey,
            String receiptNo,
            String state) {
    }

    /** 一条差异。 */
    public record Difference(
            String type,
            String woNo,
            String sku,
            String batchKey,
            String idempotencyKey,
            String localState,
            String remoteReceiptNo,
            String remoteState,
            String lastError) {

        public String typeZh() {
            return switch (type) {
                case "LOCAL_ONLY" -> "本地有对端无";
                case "REMOTE_ONLY" -> "对端有本地无";
                case "STATE_MISMATCH" -> "状态不一致";
                default -> type;
            };
        }
    }

    private ReconciliationView() {
    }

    /** 对齐键：（woNo, sku, batchKey）。 */
    private static String alignKey(String woNo, String sku, String batchKey) {
        return woNo + "|" + sku + "|" + batchKey;
    }

    /**
     * 对账：三类差异各列出。
     *
     * @param local  本地递交记录（幂等键表全部条目）
     * @param remote 对端回执
     */
    public static List<Difference> reconcile(List<IdempotencyStore.Entry> local,
                                             List<RemoteReceipt> remote) {
        Map<String, RemoteReceipt> remoteByKey = new LinkedHashMap<>();
        for (RemoteReceipt r : remote) {
            remoteByKey.put(alignKey(r.woNo(), r.sku(), r.batchKey()), r);
        }
        List<Difference> diffs = new ArrayList<>();
        Map<String, Boolean> matchedRemote = new LinkedHashMap<>();
        for (RemoteReceipt r : remote) {
            matchedRemote.put(alignKey(r.woNo(), r.sku(), r.batchKey()), false);
        }

        for (IdempotencyStore.Entry e : local) {
            String key = alignKey(e.woNo(), e.sku(), e.batchKey());
            RemoteReceipt r = remoteByKey.get(key);
            if (r == null) {
                // 本地有、对端无。
                diffs.add(new Difference("LOCAL_ONLY", e.woNo(), e.sku(), e.batchKey(),
                        e.key(), e.state(), null, null,
                        e.completed() ? null : "本地未拿到回执（待补发）"));
                continue;
            }
            matchedRemote.put(key, true);
            // 两边都有：状态/回执不一致 → STATE_MISMATCH。
            boolean stateDiffer = !e.state().equals(r.state());
            boolean receiptDiffer = e.completed() && r.receiptNo() != null
                    && !e.receiptNo().equals(r.receiptNo());
            if (stateDiffer || receiptDiffer) {
                diffs.add(new Difference("STATE_MISMATCH", e.woNo(), e.sku(), e.batchKey(),
                        e.key(), e.state(), r.receiptNo(), r.state(),
                        receiptDiffer ? "两边回执号不同：本地 " + e.receiptNo()
                                + " vs 对端 " + r.receiptNo() : null));
            }
        }
        // 对端有、本地无。
        for (RemoteReceipt r : remote) {
            String key = alignKey(r.woNo(), r.sku(), r.batchKey());
            if (!Boolean.TRUE.equals(matchedRemote.get(key))) {
                diffs.add(new Difference("REMOTE_ONLY", r.woNo(), r.sku(), r.batchKey(),
                        r.idemKey(), null, r.receiptNo(), r.state(),
                        "本地无此递交记录（核对是否漏登或他端递交）"));
            }
        }
        return List.copyOf(diffs);
    }

    /** 差异导出 CSV（与库管、厂商当面核对）。 */
    public static String toCsv(List<Difference> diffs) {
        StringBuilder sb = new StringBuilder();
        sb.append("差异类型,类型说明,工单号,件号,批次键,幂等键,本地状态,对端回执号,对端状态,备注\n");
        for (Difference d : diffs) {
            sb.append(d.type()).append(',')
                    .append(csv(d.typeZh())).append(',')
                    .append(csv(d.woNo())).append(',')
                    .append(csv(d.sku())).append(',')
                    .append(csv(d.batchKey())).append(',')
                    .append(csv(d.idempotencyKey())).append(',')
                    .append(csv(d.localState())).append(',')
                    .append(csv(d.remoteReceiptNo())).append(',')
                    .append(csv(d.remoteState())).append(',')
                    .append(csv(d.lastError())).append('\n');
        }
        return sb.toString();
    }

    /** CSV 落盘。 */
    public static void exportCsv(Path file, List<Difference> diffs) throws IOException {
        if (file.getParent() != null) {
            Files.createDirectories(file.getParent());
        }
        Files.writeString(file, toCsv(diffs), StandardCharsets.UTF_8);
    }

    private static String csv(String v) {
        if (v == null) {
            return "";
        }
        return v.contains(",") || v.contains("\"") || v.contains("\n")
                ? "\"" + v.replace("\"", "\"\"") + "\"" : v;
    }
}