package io.hospital.eqparts.writeback;

import io.hospital.eqparts.domain.SourceRef;

import java.util.List;

/**
 * 《备件调拨单》外发请求体（spec.md §2 外发字段规范 · 写侧）：
 *
 * <pre>
 * POST {itsm_base_url}/api/v1/work-orders/{wo_no}/dispatch-requests
 * 头：Authorization: Bearer $ITSM_API_TOKEN
 *     Idempotency-Key: sha256(woNo|sku|batchKey)
 * 体：{woNo, assetNo, items:[{sku, qty, location, warrantyState, evidenceRefs[]}], comment}
 * 响应：{receiptNo, acceptedAt, state}
 * </pre>
 *
 * <p>字段规范的机器可读落盘在 {@code config/itsm-dispatch-spec.json}，
 * Task 37 的契约测试逐字段比对请求体与该规范。
 *
 * <p>evidenceRefs 原样外发：对端库管审单时要点回库存占用行 / 在途单号 / 保修条款出处
 * （spec.md §4 产物 2 证据面板）。
 */
public record DispatchRequest(
        String woNo,
        String assetNo,
        List<Item> items,
        String comment) {

    public record Item(
            String sku,
            int qty,
            String location,
            String warrantyState,
            List<SourceRef> evidenceRefs) {
    }

    public DispatchRequest {
        if (woNo == null || woNo.isBlank()) {
            throw new IllegalArgumentException("递交单缺 woNo：工单号是幂等键的一部分，不得为空");
        }
        if (assetNo == null || assetNo.isBlank()) {
            throw new IllegalArgumentException("递交单缺 assetNo");
        }
        if (items == null || items.isEmpty()) {
            throw new IllegalArgumentException("递交单 items 为空：没有条目的调拨单不得外发");
        }
        for (Item item : items) {
            if (item.sku() == null || item.sku().isBlank()) {
                throw new IllegalArgumentException("递交单条目缺 sku");
            }
            if (item.qty() <= 0) {
                throw new IllegalArgumentException("条目 " + item.sku() + " 数量必须 > 0");
            }
            if (item.evidenceRefs() == null || item.evidenceRefs().isEmpty()) {
                throw new IllegalArgumentException("条目 " + item.sku() + " 缺 evidenceRefs：无出处的调拨条目不得外发");
            }
        }
    }
}