package io.hospital.eqparts.writeback;

/**
 * 待补发提示口（Task 11）：写回失败达重试上限 → pending_writeback 落盘 + 托盘提示。
 * Task 12 的 TrayController 接真实托盘角标；测试用计数替身断言「提示真的发出来了」。
 */
public interface PendingNotifier {

    void onPendingWriteback(int pendingCount, String lastError);

    PendingNotifier NOOP = (count, error) -> {
    };
}