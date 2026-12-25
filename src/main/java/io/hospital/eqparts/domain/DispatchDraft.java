package io.hospital.eqparts.domain;

import java.util.List;

/**
 * 《备件调拨单》草稿。
 *
 * <p>草稿 ≠ 已生效事实：{@code submitGate.open} 为 false 时，
 * 任何路径都不产生一次外发调用（本轮竖切固定 {@code externalCalls = 0}）。
 */
public record DispatchDraft(
        String draftNo,
        String generatedAt,
        String mode,
        String woNo,
        String assetNo,
        String model,
        String suffix,
        String faultDate,
        String sourceFile,
        String sourceSheet,
        int sourceRows,
        List<Conclusion> conclusions,
        Summary summary,
        SubmitGate submitGate) {

    public record Summary(int total, int accept, int reject, int unresolved) {
    }

    /**
     * @param open          是否允许外发递交
     * @param reason        为什么还不行（工程师能看懂的中文）
     * @param externalCalls 本轮实际发生的外发调用次数（未经确认必须恒为 0）
     */
    public record SubmitGate(boolean open, String reason, int externalCalls) {
    }
}
