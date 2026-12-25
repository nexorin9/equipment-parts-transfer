package io.hospital.eqparts.agent;

import io.hospital.eqparts.adapters.HttpProblem;
import io.hospital.eqparts.adapters.ProblemSlugs;

/**
 * 失败分级器（Task 26）：按 HttpProblem 的 problemSlug 映射
 * RECOVERABLE / FATAL；非 HttpProblem 的运行时异常默认 RECOVERABLE
 * （瞬时故障可重试），批量上下文中的单件失败由 BatchEvaluator 标 PARTIAL。
 */
public final class FailureClassifier {

    private FailureClassifier() {
    }

    public static FailureClass classify(ToolResult result) {
        if (result == null || result.ok()) {
            return null;
        }
        HttpProblem problem = result.problem();
        if (problem != null) {
            return classifySlug(problem.problemSlug());
        }
        // 无统一错误形状的异常：默认按可恢复处理（重试上限由降级矩阵守住）。
        return FailureClass.RECOVERABLE;
    }

    public static FailureClass classifySlug(String slug) {
        if (slug == null) {
            return FailureClass.RECOVERABLE;
        }
        return switch (slug) {
            // 可恢复：超时 / 服务不可用 / 限流（换路径或退避重试有意义）。
            case ProblemSlugs.SOURCE_TIMEOUT,
                 ProblemSlugs.SOURCE_UNAVAILABLE,
                 ProblemSlugs.HTTP_RATE_LIMITED -> FailureClass.RECOVERABLE;
            // 不可恢复：凭据 / 字段改名 / 数据损坏 / 对象不存在 / 空数据源 —— 需人处理。
            case ProblemSlugs.SOURCE_UNAUTHORIZED,
                 ProblemSlugs.SOURCE_MISSING_COLUMN,
                 ProblemSlugs.SOURCE_CORRUPT,
                 ProblemSlugs.SOURCE_NOT_FOUND,
                 ProblemSlugs.SOURCE_EMPTY,
                 ProblemSlugs.FILE_HEADER_NOT_FOUND,
                 ProblemSlugs.HTTP_BAD_STATUS,
                 ProblemSlugs.DB_QUERY_FAILED -> FailureClass.FATAL;
            default -> FailureClass.RECOVERABLE;
        };
    }

    /** 人类可读的整轮停止原因（FATAL 用，不吞错误、不用黑话）。 */
    public static String readableReason(ToolResult result) {
        HttpProblem problem = result == null ? null : result.problem();
        if (problem != null) {
            return problem.title() + "：" + problem.detail() + "（" + problem.hint() + "）";
        }
        return result == null ? "工具失败" : result.failureDetail();
    }
}