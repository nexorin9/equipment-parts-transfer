package io.hospital.eqparts.agent;

import io.hospital.eqparts.domain.AgentMode;
import io.hospital.eqparts.domain.ToolFamily;

import java.util.EnumSet;
import java.util.Set;

/**
 * 模式 profile —— 同一循环上的「人格 + 工具白名单 + 写策略」
 * （spec.md §11 参考地基：AgentMode 是 profile 不是分叉代码路径）。
 *
 * <ul>
 *   <li>{@code ASK}（查）：白名单 = {READ}，写策略 = NONE；</li>
 *   <li>{@code PLAN}（起草）：白名单 = {READ, MUTATE}，写策略 = LOCAL_ONLY（只动本机草稿）；</li>
 *   <li>{@code EDIT}（递交）：白名单 = {READ, MUTATE, ACT}，写策略 = EXTERNAL。</li>
 * </ul>
 */
public record ModeProfile(
        AgentMode mode,
        String persona,
        Set<ToolFamily> allowedFamilies,
        WritePolicy writePolicy) {

    public enum WritePolicy {
        NONE("不动任何状态"),
        LOCAL_ONLY("只动本机草稿与线程账"),
        EXTERNAL("允许外发写回 ITSM");

        private final String zh;

        WritePolicy(String zh) {
            this.zh = zh;
        }

        public String zh() {
            return zh;
        }
    }

    public static ModeProfile of(AgentMode mode) {
        return switch (mode) {
            case ASK -> new ModeProfile(AgentMode.ASK,
                    "你正在帮维修工程师查备件现状：只读工具，不起草、不外发。",
                    EnumSet.of(ToolFamily.READ), WritePolicy.NONE);
            case PLAN -> new ModeProfile(AgentMode.PLAN,
                    "你正在起草《备件调拨单》：可以取数、可以落本机草稿，递交前必须停下来等工程师逐条勾选。",
                    EnumSet.of(ToolFamily.READ, ToolFamily.MUTATE), WritePolicy.LOCAL_ONLY);
            case EDIT -> new ModeProfile(AgentMode.EDIT,
                    "你正在递交已确认的调拨单：外发写回 ITSM，每一次调用都留痕。",
                    EnumSet.of(ToolFamily.READ, ToolFamily.MUTATE, ToolFamily.ACT),
                    WritePolicy.EXTERNAL);
        };
    }

    public boolean allows(ToolFamily family) {
        return allowedFamilies.contains(family);
    }

    /** 越权派发时的可读拒绝原因（给工程师看，不是异常栈）。 */
    public String rejectionReason(String toolName, ToolFamily family) {
        return "模式「" + mode.zh() + "」不允许调用工具 " + toolName
                + "（家族：" + family.zh() + "）；"
                + (mode == AgentMode.ASK
                        ? "查模式只读取数，不起草不外发；起草请切到「起草」模式，递交请切到「递交」模式。"
                        : "外发写回只能在「递交」模式下、且逐条确认闸门通过后发生。");
    }
}