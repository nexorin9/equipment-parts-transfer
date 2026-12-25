package io.hospital.eqparts.domain;

/**
 * Agent 三档模式（spec.md §11 参考地基：「模式不是分叉代码路径，而是同一循环上的
 * profile —— 人格 + 工具白名单 + 写策略」）。
 *
 * <p>本产品的三档用院内口语命名：**查 / 起草 / 递交**。
 * ASK = {READ} ⊂ PLAN = {READ, MUTATE} ⊂ EDIT = {READ, MUTATE, ACT}。
 */
public enum AgentMode {

    /** 查：只读工具，不动任何本地与外部状态。 */
    ASK("查"),

    /** 起草：只读 + 本地草稿（MUTATE 仅及本机），仍不外发。 */
    PLAN("起草"),

    /** 递交：允许外发写回（ACT），且必须已过逐条确认闸门。 */
    EDIT("递交");

    private final String zh;

    AgentMode(String zh) {
        this.zh = zh;
    }

    public String zh() {
        return zh;
    }
}