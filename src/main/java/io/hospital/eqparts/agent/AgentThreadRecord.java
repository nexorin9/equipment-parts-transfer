package io.hospital.eqparts.agent;

import io.hospital.eqparts.domain.AgentMode;
import io.hospital.eqparts.domain.ThreadStatus;

/**
 * 线程记录（落本机存储的一行）：状态 + 模式 + 当前草稿 JSON。
 *
 * <p>草稿以 JSON 全文留存 —— 挂起 / 恢复、进程重启后重建、版本链对比
 * （Task 27）都从存储读回，不依赖内存对象还活着。
 */
public record AgentThreadRecord(
        String threadId,
        String woNo,
        String assetNo,
        ThreadStatus status,
        AgentMode mode,
        String draftJson,
        String createdAt,
        String updatedAt) {
}