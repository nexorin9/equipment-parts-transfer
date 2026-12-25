package io.hospital.eqparts.agent;

import io.hospital.eqparts.adapters.HttpProblem;

/**
 * 工具派发结果：成功 / 被拒绝（越权或未知工具或入参不合契约，给可读原因）/
 * 失败（可恢复，标「未取到」）/ 契约违例（返回结构不合契约，走降级不计结论）。
 *
 * <p>被拒绝不是异常栈 —— 工程师与窗口看到的是「为什么不行、下一步找谁」。
 * 失败时若携带 {@link HttpProblem}（统一错误形状），失败分级器按 slug 分级
 * （Task 26：RECOVERABLE / FATAL / PARTIAL）；契约违例（Task 28）计入降级矩阵。
 */
public record ToolResult(
        boolean ok,
        Object output,
        String rejectionReason,
        String failureDetail,
        HttpProblem problem,
        boolean contractViolation) {

    public static ToolResult ok(Object output) {
        return new ToolResult(true, output, null, null, null, false);
    }

    public static ToolResult rejected(String reason) {
        return new ToolResult(false, null, reason, null, null, false);
    }

    public static ToolResult failed(String detail) {
        return new ToolResult(false, null, null, detail, null, false);
    }

    public static ToolResult failed(HttpProblem problem) {
        return new ToolResult(false, null, null,
                problem.problemSlug() + " · " + problem.title() + " · " + problem.detail(),
                problem, false);
    }

    /** 契约违例：工具返回了不合契约的形状 —— 记违例、走降级、不当结论。 */
    public static ToolResult contractViolation(String detail) {
        return new ToolResult(false, null, null, detail, null, true);
    }

    public boolean rejected() {
        return !ok && rejectionReason != null;
    }

    public boolean failed() {
        return !ok && failureDetail != null;
    }
}