package io.hospital.eqparts.agent;

/**
 * append-only 事件账的一行（spec.md §11：事件按 threadId + 单调 key 升序，
 * 工具调用先于其结果落盘）。seq 由存储层分配，进程内单调递增。
 *
 * <p>事件类型（type）：TURN_STARTED / TOOL_CALL / TOOL_RESULT / TOOL_FAILED /
 * DRAFT_SAVED / SUSPENDED / CONFIRMED / SUBMITTED / RECEIPT / REJECTED /
 * ILLEGAL_TRANSITION / RESUMED。payload 是工程师能看懂的中文或结构化摘要，
 * **绝不放凭据**（泄漏扫描守住）。
 */
public record EventRecord(
        String threadId,
        long seq,
        String type,
        String payload,
        String at) {

    public String display() {
        return "#" + seq + " " + type + " · " + payload;
    }
}