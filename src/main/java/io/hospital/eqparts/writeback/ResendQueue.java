package io.hospital.eqparts.writeback;

import com.fasterxml.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;

/**
 * 补发执行（Task 39，writeback v4）：网络抖动或对端停机时递交不能丢。
 *
 * <p>对 pending_writeback 队列逐条**按原幂等键重投**（原始请求体反序列化 +
 * 原 batchKey → 键确定性不变）：
 * <ul>
 *   <li>命中（对端已有同键回执）→ 取回同一回执号，不生成第二张单 → 出队；</li>
 *   <li>成功拿到新回执 → 出队；</li>
 *   <li>仍失败 → 保留队列，尝试次数 +1，最后错误更新。</li>
 * </ul>
 * 每轮补发后托盘提示待补发条数（PendingNotifier）。
 */
public final class ResendQueue {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    /** 补发一轮的结果。 */
    public record ResendReport(
            int succeeded,
            int stillPending,
            List<String> details) {
    }

    private ResendQueue() {
    }

    /**
     * 补发一轮。
     *
     * @param pendingStore 补发队列
     * @param client       写回客户端（submit 内部按请求体 + batchKey 重算幂等键 = 原键）
     * @param notifier     托盘提示（补发后待补发条数）
     * @param operator     补发操作人（留痕）
     */
    public static ResendReport flush(PendingWritebackStore pendingStore,
                                     DispatchRequestClient client,
                                     PendingNotifier notifier,
                                     String operator) {
        int succeeded = 0;
        int stillPending = 0;
        List<String> details = new ArrayList<>();
        for (PendingWritebackStore.PendingEntry entry : pendingStore.list()) {
            String label = entry.woNo() + "/" + entry.sku();
            try {
                DispatchRequest request = deserialize(entry.requestBody());
                DispatchRequestClient.SubmitResult result =
                        client.submit(request, entry.batchKey(), operator);
                if (result.ok()) {
                    pendingStore.remove(entry.idemKey());
                    succeeded++;
                    details.add("补发成功 " + label + " · 回执 " + result.receiptNo()
                            + (result.replayed() ? "（同键命中，未二次外发）" : ""));
                } else {
                    PendingWritebackStore.PendingEntry updated =
                            pendingStore.markFailed(entry.idemKey(), result.failureDetail());
                    stillPending++;
                    details.add("补发仍失败 " + label + " · 第 " + updated.attempts()
                            + " 次尝试：" + result.failureDetail());
                }
            } catch (IOException e) {
                pendingStore.markFailed(entry.idemKey(), "请求体反序列化失败：" + e.getMessage());
                stillPending++;
                details.add("补发异常 " + label + "：" + e.getMessage());
            } catch (RuntimeException e) {
                pendingStore.markFailed(entry.idemKey(), "补发异常：" + e.getMessage());
                stillPending++;
                details.add("补发异常 " + label + "：" + e.getMessage());
            }
        }
        // 托盘提示：补发后待补发条数。
        notifier.onPendingWriteback(pendingStore.count(),
                "补发一轮后仍有 " + pendingStore.count() + " 条待补发");
        return new ResendReport(succeeded, stillPending, List.copyOf(details));
    }

    /** 原始请求体反序列化（DispatchRequest 构造校验随带：坏体 → IOException → 计失败）。 */
    static DispatchRequest deserialize(String json) throws IOException {
        return MAPPER.readValue(json, DispatchRequest.class);
    }
}