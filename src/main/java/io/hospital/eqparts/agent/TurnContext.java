package io.hospital.eqparts.agent;

import io.hospital.eqparts.domain.DemandRequest;

/**
 * 一轮提问的上下文：工单需求 + 库房编号（读库存与占用工具的入参）。
 */
public record TurnContext(
        DemandRequest request,
        String warehouse) {
}