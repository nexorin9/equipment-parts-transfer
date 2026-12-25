package io.hospital.eqparts.domain;

/**
 * 内部统一结构：一条「某个工单在某个设备上要用某个件」的库存快照。
 *
 * <p>三种取数形态（文件投递 / 正式接口 / 只读库视图）都必须产出这个结构，
 * 且同一份样例走三条路要逐字段相等。字段口径见 spec.md §2。
 *
 * <p>数值字段用包装类型：{@code null} 表示「源头就没有这个值」，
 * 与「值为 0」是两种完全不同的情况 —— 缺占用量必须拒判，不得当成 0。
 */
public record PartsSnapshot(
        String woNo,
        String assetNo,
        String model,
        String suffix,
        String serialNo,
        String sku,
        Integer onHand,
        Integer reserved,
        String inTransitEta,
        String location,
        String warrantyFrom,
        String warrantyTo,
        String vendor,
        String contractNo,
        SourceRef sourceRef) {

    /** 可用量 = 在库 − 占用；占用缺失时返回 null（调用方必须按缺失拒判）。 */
    public Integer availableQty() {
        if (onHand == null || reserved == null) {
            return null;
        }
        return onHand - reserved;
    }
}
