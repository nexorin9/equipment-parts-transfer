package io.hospital.eqparts.agent;

/**
 * 工具失败三级分类（Task 26，agent v3）。
 *
 * <p>工具失败不是一种失败：
 * <ul>
 *   <li>{@link #RECOVERABLE} —— 可恢复（超时 / 5xx / 连接失败 / 限流）：
 *       退避重试 ≤ 矩阵上限，仍失败则该结论标「未取到」，绝不编造数值；</li>
 *   <li>{@link #FATAL} —— 不可恢复（401 凭据无效 / 字段改名 / 数据源损坏 / 找不到对象）：
 *       整轮停止并给人可读原因，错误不吞掉；</li>
 *   <li>{@link #PARTIAL} —— 部分成功（批量里部分条目缺字段/失败）：
 *       保留成功条目，失败条目单列并各带原因。</li>
 * </ul>
 */
public enum FailureClass {

    RECOVERABLE("可恢复"),
    FATAL("不可恢复"),
    PARTIAL("部分成功");

    private final String zh;

    FailureClass(String zh) {
        this.zh = zh;
    }

    public String zh() {
        return zh;
    }
}