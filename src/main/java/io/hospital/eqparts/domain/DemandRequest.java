package io.hospital.eqparts.domain;

import java.util.List;

/**
 * 工单需求：工程师到场时手上那一单要什么件。
 *
 * <p>这是判定的「左半边」——从院端 ITSM 需求单带下来的权威事实；
 * 右半边是库存导出。两者对不上才算问题。
 */
public record DemandRequest(
        String woNo,
        String assetNo,
        String serialNo,
        String model,
        String suffix,
        String faultDate,
        List<DemandItem> items) {

    public record DemandItem(String sku, int qty) {
    }
}
