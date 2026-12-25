package io.hospital.eqparts.agent;

import io.hospital.eqparts.domain.DispatchDraft;

/**
 * 恢复递交的结果：闸门未过 / 越权被拒 / 递交成功（回执号）/ 工具失败。
 *
 * @param externalCalls 本轮恢复路径实际发生的外发调用次数（闸门未过恒为 0）
 */
public record SubmitOutcome(
        boolean submitted,
        DispatchDraft.SubmitGate gate,
        String receiptNo,
        String rejectionReason,
        int externalCalls) {

    public static SubmitOutcome blocked(DispatchDraft.SubmitGate gate) {
        return new SubmitOutcome(false, gate, null, gate.reason(), 0);
    }

    public static SubmitOutcome rejectedByMode(String reason) {
        return new SubmitOutcome(false, null, null, reason, 0);
    }

    public static SubmitOutcome completed(String receiptNo, int externalCalls) {
        return new SubmitOutcome(true, null, receiptNo, null, externalCalls);
    }

    public static SubmitOutcome toolFailed(String detail, int externalCalls) {
        return new SubmitOutcome(false, null, null, detail, externalCalls);
    }
}