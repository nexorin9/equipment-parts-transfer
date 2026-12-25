package io.hospital.eqparts.agent;

import io.hospital.eqparts.domain.ThreadStatus;

/**
 * 非法状态迁移异常：抛错之前必须先在事件账留痕（ILLEGAL_TRANSITION），
 * 让「谁想把线程从哪跳到哪」可复盘（CLAUDE.md Phase 4：失败不静默）。
 */
public class IllegalThreadTransitionException extends RuntimeException {

    private final String threadId;
    private final ThreadStatus from;
    private final ThreadStatus to;

    public IllegalThreadTransitionException(String threadId, ThreadStatus from, ThreadStatus to) {
        super("线程 " + threadId + " 的非法状态迁移：" + from.zh() + " → " + to.zh()
                + "；" + from.zh() + " 只允许迁移到 " + from.allowedNext().stream()
                .map(ThreadStatus::zh).reduce((a, b) -> a + "、" + b).orElse("（终态）"));
        this.threadId = threadId;
        this.from = from;
        this.to = to;
    }

    public String threadId() {
        return threadId;
    }

    public ThreadStatus from() {
        return from;
    }

    public ThreadStatus to() {
        return to;
    }
}