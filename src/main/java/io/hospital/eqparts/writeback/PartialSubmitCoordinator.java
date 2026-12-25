package io.hospital.eqparts.writeback;

import com.fasterxml.jackson.databind.JsonNode;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 部分成功与逐条回执（Task 38，writeback v3）。
 *
 * <p>多件调拨单常有一件被拒（该件无货或已被占用），此时既不能整单回滚，
 * 也不能把已成功的条目再交一次。本类处理对端的逐条结果：
 * <ul>
 *   <li>成功条目 → 生成回执（{@link ItemReceipt}，与草稿条目绑定）；</li>
 *   <li>失败条目 → 保留原因，可单独重试（拆成「已成功的一张 + 待重试的一张」）；</li>
 *   <li>对端未返回逐条结果的条目 → 保守进待重试（绝不静默当成功）。</li>
 * </ul>
 *
 * <p>重试沿用该条目集的幂等键（{@link IdempotencyKey#generateForDispatch}）：
 * 同一批失败条目重试两次 → 同键命中 → 取回同一回执号，不生成第二张单。
 */
public final class PartialSubmitCoordinator {

    /** 一条逐条回执：与草稿条目（sku + qty）绑定。 */
    public record ItemReceipt(
            String sku,
            int qty,
            boolean accepted,
            String receiptNo,
            String acceptedAt,
            String failureReason) {
    }

    /**
     * 拆分结果：
     *
     * @param acceptedPart 已成功的一张（成功条目；全失败 = null）
     * @param retryPart    待重试的一张（失败条目；全成功 = null）
     * @param receipts     逐条回执（与草稿条目一一对应）
     * @param allAccepted  全部成功
     * @param allFailed    全部失败
     */
    public record SplitResult(
            DispatchRequest acceptedPart,
            DispatchRequest retryPart,
            List<ItemReceipt> receipts,
            boolean allAccepted,
            boolean allFailed) {
    }

    private PartialSubmitCoordinator() {
    }

    /**
     * 处理对端逐条结果。
     *
     * @param original      原调拨单
     * @param responseNode  对端响应（含 items[] = [{sku, state, reason}]）
     * @param slipReceiptNo 单级回执号（成功条目共享）
     * @param acceptedAt    对端受理时间
     */
    public static SplitResult process(DispatchRequest original, JsonNode responseNode,
                                      String slipReceiptNo, String acceptedAt) {
        Map<String, JsonNode> bySku = new LinkedHashMap<>();
        JsonNode items = responseNode == null ? null : responseNode.get("items");
        if (items != null && items.isArray()) {
            for (JsonNode r : items) {
                if (r.hasNonNull("sku")) {
                    bySku.put(r.get("sku").asText(), r);
                }
            }
        }

        List<ItemReceipt> receipts = new ArrayList<>();
        List<DispatchRequest.Item> accepted = new ArrayList<>();
        List<DispatchRequest.Item> failed = new ArrayList<>();
        for (DispatchRequest.Item item : original.items()) {
            JsonNode r = bySku.get(item.sku());
            boolean ok;
            String reason = null;
            if (r == null) {
                // 对端没给这条的结果：保守进待重试，绝不静默当成功。
                ok = false;
                reason = "对端未返回逐条结果（保守置待重试）";
            } else {
                String state = r.hasNonNull("state") ? r.get("state").asText() : "ACCEPTED";
                ok = "ACCEPTED".equals(state);
                reason = r.hasNonNull("reason") ? r.get("reason").asText() : null;
            }
            receipts.add(new ItemReceipt(item.sku(), item.qty(), ok,
                    ok ? slipReceiptNo : null,
                    ok ? acceptedAt : null,
                    ok ? null : reason));
            (ok ? accepted : failed).add(item);
        }

        DispatchRequest acceptedPart = accepted.isEmpty() ? null
                : new DispatchRequest(original.woNo(), original.assetNo(),
                        List.copyOf(accepted), original.comment());
        DispatchRequest retryPart = failed.isEmpty() ? null
                : new DispatchRequest(original.woNo(), original.assetNo(),
                        List.copyOf(failed), original.comment());
        return new SplitResult(acceptedPart, retryPart, List.copyOf(receipts),
                failed.isEmpty(), accepted.isEmpty());
    }
}