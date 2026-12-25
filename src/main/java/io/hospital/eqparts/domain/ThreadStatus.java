package io.hospital.eqparts.domain;

import java.util.List;

/**
 * 线程状态机（plan.md §4：CAS 迁移，落本机存储）。
 *
 * <pre>
 * IDLE ──提问──▶ RUNNING ──出草稿──▶ DRAFTED ──需人工确认──▶ AWAITING_CONFIRMATION
 *                                              │                        │批准
 *                                          全部确认 ◀────────────────────┘
 *                                              ▼
 *                  SUBMITTED ──拿到回执号──▶ COMPLETED
 * </pre>
 *
 * <p>分支：RUNNING / AWAITING_CONFIRMATION / SUBMITTED 可进 REJECTED（放弃 / 拒判 /
 * 递交失败不重试）；REJECTED 为终态。非法迁移抛错并在事件账留痕
 * （CLAUDE.md Phase 4：失败不静默）。
 */
public enum ThreadStatus {

    IDLE("空闲"),
    RUNNING("运行中"),
    DRAFTED("已出草稿"),
    AWAITING_CONFIRMATION("待人工确认"),
    CONFIRMED("已确认"),
    SUBMITTED("已递交"),
    COMPLETED("已完成"),
    REJECTED("已拒绝");

    private final String zh;

    ThreadStatus(String zh) {
        this.zh = zh;
    }

    public String zh() {
        return zh;
    }

    /** 合法迁移表：key 的每一个 value 都是允许直达的下一状态。 */
    private static final java.util.Map<ThreadStatus, List<ThreadStatus>> EDGES = java.util.Map.of(
            IDLE, List.of(RUNNING, REJECTED),
            RUNNING, List.of(DRAFTED, IDLE, REJECTED),
            DRAFTED, List.of(AWAITING_CONFIRMATION, REJECTED),
            AWAITING_CONFIRMATION, List.of(CONFIRMED, DRAFTED, REJECTED),
            CONFIRMED, List.of(SUBMITTED, DRAFTED, REJECTED),
            SUBMITTED, List.of(COMPLETED, REJECTED),
            COMPLETED, List.of(),
            REJECTED, List.of());

    public boolean canTransitionTo(ThreadStatus next) {
        return EDGES.get(this).contains(next);
    }

    public List<ThreadStatus> allowedNext() {
        return EDGES.get(this);
    }

    public boolean isTerminal() {
        return this == COMPLETED || this == REJECTED;
    }
}