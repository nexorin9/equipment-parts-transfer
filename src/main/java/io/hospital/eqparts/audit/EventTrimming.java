package io.hospital.eqparts.audit;

import io.hospital.eqparts.agent.EventRecord;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;

/**
 * 事件裁剪（Task 40，audit v3）：本机 SQLite 会随月份积累变大，需要一条
 * **可预期的演进路径**——超过保留窗口的线程事件按「保留最近 N 轮 +
 * 保留带回执的终态」裁剪，**裁剪记录可查**（THREAD_TRIMMED 事件留痕）。
 *
 * <p>保护清单（永不裁）：
 * <ul>
 *   <li>{@code THREAD_CREATED} —— 线程身份；</li>
 *   <li>{@code RECEIPT} / {@code COMPLETED} / {@code SUBMITTED} —— 带回执的终态
 *       （对账与复盘的锚点）；</li>
 *   <li>{@code THREAD_TRIMMED} —— 裁剪记录本身。</li>
 * </ul>
 *
 * <p>裁剪后审计链由 {@link LocalStore#trimEvents} 重建（首个保留事件 prev_hash
 * 回空串），{@code verifyAuditChain} 仍须通过——任何未经裁剪留痕的改写依然现形。
 * 裁剪与备份**不触碰 tests/gold 与 reports 下的证据文件**（只动数据目录的库）。
 */
public final class EventTrimming {

    /** 裁剪报告。 */
    public record TrimReport(
            String threadId,
            int keptEvents,
            int trimmedEvents,
            List<String> trimLog) {
    }

    private static final Set<String> PROTECTED_TYPES = Set.of(
            "THREAD_CREATED", "RECEIPT", "COMPLETED", "SUBMITTED", "THREAD_TRIMMED");

    private EventTrimming() {
    }

    /**
     * 对一个线程做事件裁剪。
     *
     * @param repo      线程账存储
     * @param threadId  线程
     * @param keepTurns 保留最近多少轮（TURN_STARTED 起算）
     */
    public static TrimReport trim(ThreadRepository repo, String threadId, int keepTurns) {
        List<EventRecord> all = repo.events(threadId);
        // 轮次边界：TURN_STARTED 事件的 seq（升序）。
        List<Long> turnStarts = new ArrayList<>();
        for (EventRecord e : all) {
            if ("TURN_STARTED".equals(e.type())) {
                turnStarts.add(e.seq());
            }
        }
        if (keepTurns < 1) {
            throw new IllegalArgumentException("保留轮数必须 ≥ 1：" + keepTurns);
        }
        if (turnStarts.size() <= keepTurns) {
            return new TrimReport(threadId, all.size(), 0,
                    List.of("无需裁剪：轮数 " + turnStarts.size() + " 未超保留窗口 " + keepTurns));
        }
        long cutoff = turnStarts.get(turnStarts.size() - keepTurns);
        List<Long> toDelete = new ArrayList<>();
        for (EventRecord e : all) {
            if (e.seq() < cutoff && !PROTECTED_TYPES.contains(e.type())) {
                toDelete.add(e.seq());
            }
        }
        if (toDelete.isEmpty()) {
            return new TrimReport(threadId, all.size(), 0,
                    List.of("无需裁剪：窗口外没有可裁事件（终态受保护）"));
        }

        int deleted = repo.trimEvents(threadId, toDelete);
        // 裁剪记录留痕（可查）：裁了多少、seq 范围、保留窗口。
        String log = "裁剪 " + deleted + " 条事件（seq " + toDelete.get(0) + "–"
                + toDelete.get(toDelete.size() - 1) + "），保留最近 " + keepTurns
                + " 轮 + 终态带回执事件（THREAD_CREATED/RECEIPT/COMPLETED/SUBMITTED）";
        repo.appendEvent(threadId, "THREAD_TRIMMED", log);
        return new TrimReport(threadId, all.size() - deleted + 1, deleted, List.of(log));
    }
}