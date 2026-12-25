package io.hospital.eqparts.agent;

/**
 * 整轮停止异常（Task 26 FATAL 级）：不可恢复的失败（凭据无效 / 字段改名 /
 * 数据源损坏 / 对象不存在）→ 整轮停止并给人可读原因，错误不吞掉。
 */
public class AgentFatalException extends RuntimeException {

    private final FailureClass failureClass;

    public AgentFatalException(String message, FailureClass failureClass) {
        super(message);
        this.failureClass = failureClass;
    }

    public FailureClass failureClass() {
        return failureClass;
    }
}