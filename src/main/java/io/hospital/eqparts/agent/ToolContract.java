package io.hospital.eqparts.agent;

import io.hospital.eqparts.domain.ToolFamily;

import java.util.Map;

/**
 * 工具契约：名字 + 家族 + 写策略 + 入参 JSON Schema + 返回结构 + 处理实现。
 *
 * <p>Task 28（agent v5）：模型只出工具调用，**参数 schema 由工具目录固定 ——
 * 模型不得自造字段**；入参校验（类型/必填/枚举/长度/件号与资产号格式）与
 * 返回结构校验在 {@link ToolCatalog#dispatch} 执行，不合契约的调用被拒并给可读原因，
 * 畸形返回记契约违例走降级，不当结论。
 *
 * <p>兼容构造：不带 schema 的旧契约（inputSchema/returnShape = null）跳过校验，
 * 供历史测试与特殊工具使用；标准工具一律走 {@link AgentTools#standard} 的带契约注册。
 */
public record ToolContract(
        String name,
        ToolFamily family,
        ModeProfile.WritePolicy writePolicy,
        String description,
        ToolHandler handler,
        ToolSchema.InputSchema inputSchema,
        ToolSchema.ReturnShape returnShape) {

    @FunctionalInterface
    public interface ToolHandler {
        /**
         * 执行工具。实现方：成功返回 {@link ToolResult#ok}；
         * 取数失败（超时/服务异常）抛 RuntimeException —— 由派发器记为
         * 「一次可恢复失败」，不中断整轮（spec.md §11 failTool 语义）。
         */
        ToolResult execute(Map<String, Object> args);
    }

    /** 旧式 5 参契约（无 schema → 跳过入参/返回校验）。 */
    public ToolContract(String name, ToolFamily family, ModeProfile.WritePolicy writePolicy,
                        String description, ToolHandler handler) {
        this(name, family, writePolicy, description, handler, null, null);
    }

    public ToolContract {
        if (name == null || name.isBlank()) {
            throw new IllegalArgumentException("工具名不能为空");
        }
        if (family == null) {
            throw new IllegalArgumentException("工具 " + name + " 缺少家族声明");
        }
        if (writePolicy == null) {
            throw new IllegalArgumentException("工具 " + name + " 缺少写策略声明");
        }
        if (handler == null) {
            throw new IllegalArgumentException("工具 " + name + " 缺少处理实现");
        }
        // 注册时即校验 schema 可编译（不留「看起来注册了其实不能用」的工具）。
        if (inputSchema != null) {
            var problems = inputSchema.check();
            if (!problems.isEmpty()) {
                throw new IllegalArgumentException(
                        "工具 " + name + " 入参 schema 自检失败：" + String.join("；", problems));
            }
        }
        if (returnShape != null) {
            var problems = returnShape.check();
            if (!problems.isEmpty()) {
                throw new IllegalArgumentException(
                        "工具 " + name + " 返回结构自检失败：" + String.join("；", problems));
            }
        }
    }
}