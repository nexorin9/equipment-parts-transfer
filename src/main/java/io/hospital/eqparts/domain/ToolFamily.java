package io.hospital.eqparts.domain;

/**
 * 工具家族（spec.md §11：5 个院内工具按 READ / MUTATE / ACT 分族）。
 *
 * <ul>
 *   <li>{@link #READ} —— 读资产 / 读库存与占用 / 读保修 / 读历史工单：只取数，不改状态；</li>
 *   <li>{@link #MUTATE} —— 存草稿等本地状态变更：只动本机 SQLite，不外发；</li>
 *   <li>{@link #ACT} —— 写回 ITSM：唯一改变真实业务状态的家族，
 *       必须 EDIT 模式 + 逐条确认闸门双开才允许派发。</li>
 * </ul>
 */
public enum ToolFamily {
    READ("只读"),
    MUTATE("本地变更"),
    ACT("外发写回");

    private final String zh;

    ToolFamily(String zh) {
        this.zh = zh;
    }

    public String zh() {
        return zh;
    }

    /** 家族授权偏序：READ ⊂ MUTATE ⊂ ACT（高档模式允许低档家族，反之禁止）。 */
    public boolean allowedIn(AgentMode mode) {
        return switch (mode) {
            case ASK -> this == READ;
            case PLAN -> this == READ || this == MUTATE;
            case EDIT -> true;
        };
    }
}