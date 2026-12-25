package io.hospital.eqparts.domain;

import java.util.List;

/**
 * 一条判定结论 —— 也就是工程师在证据面板上看到的一行。
 *
 * <p>三个硬约束：
 * <ul>
 *   <li>每条结论至少一个 {@link SourceRef}，能点回原文件的那一行、那个字段、那个原值；</li>
 *   <li>缺字段必须点名（{@code missingFields}），不允许静默兜底；</li>
 *   <li>脏值必须点名（{@code dirtyFields}），不允许悄悄修正。</li>
 * </ul>
 */
public record Conclusion(
        String sku,
        int demandQty,
        Verdict verdict,
        ReasonCode reason,
        String detail,
        List<String> missingFields,
        List<String> dirtyFields,
        List<SourceRef> evidenceRefs,
        Integer availableQty,
        String warrantyState,
        String warrantyBasis,
        String inTransitEta,
        String location) {

    public static Conclusion accepted(
            String sku,
            int demandQty,
            String detail,
            List<SourceRef> refs,
            Integer availableQty,
            String warrantyState,
            String warrantyBasis,
            String inTransitEta,
            String location) {
        return new Conclusion(sku, demandQty, Verdict.ACCEPT, ReasonCode.BINDING_CONFIRMED, detail,
                List.of(), List.of(), refs, availableQty, warrantyState, warrantyBasis, inTransitEta, location);
    }

    public static Conclusion rejected(
            String sku,
            int demandQty,
            ReasonCode reason,
            String detail,
            List<String> missingFields,
            List<String> dirtyFields,
            List<SourceRef> refs) {
        return new Conclusion(sku, demandQty, Verdict.REJECT, reason, detail,
                missingFields, dirtyFields, refs, null, null, null, null, null);
    }

    public static Conclusion unresolved(
            String sku,
            int demandQty,
            ReasonCode reason,
            String detail,
            List<String> missingFields,
            List<String> dirtyFields,
            List<SourceRef> refs) {
        return new Conclusion(sku, demandQty, Verdict.UNRESOLVED, reason, detail,
                missingFields, dirtyFields, refs, null, null, null, null, null);
    }
}
