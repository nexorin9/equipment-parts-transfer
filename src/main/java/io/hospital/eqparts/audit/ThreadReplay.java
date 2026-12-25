package io.hospital.eqparts.audit;

import io.hospital.eqparts.agent.EventRecord;

import java.util.ArrayList;
import java.util.List;

/**
 * 线程账回放（Task 9 基础版；Task 29 扩展为全链路视图 + 审计包导出）。
 *
 * <p>按 seq 升序重建一轮完整问答：提问 → 取数 → 结论 → 确认 → 递交 → 回执，
 * 每步带时间戳。另提供「最近 N 轮」投影（容量演进：上下文只取最近 N 轮，
 * Task 25 在其上做 token 估算与裁剪）。
 */
public final class ThreadReplay {

    private final ThreadRepository repo;

    public ThreadReplay(ThreadRepository repo) {
        this.repo = repo;
    }

    /** 完整回放：人读的一行一步。 */
    public List<String> replay(String threadId) {
        List<String> lines = new ArrayList<>();
        for (EventRecord e : repo.events(threadId)) {
            lines.add(e.at() + "  " + e.display());
        }
        return lines;
    }

    /** 断点续放（Task 29 用）：从 afterSeq 之后重放到末尾。 */
    public List<String> replayFrom(String threadId, long afterSeq) {
        List<String> lines = new ArrayList<>();
        for (EventRecord e : repo.eventsFrom(threadId, afterSeq)) {
            lines.add(e.at() + "  " + e.display());
        }
        return lines;
    }

    /**
     * 上下文投影：按 TURN_STARTED 分组，只取最近 maxTurns 轮的事件。
     * 超窗裁剪的 token 估算与「未结结论优先」在 Task 25 落地。
     */
    public List<EventRecord> projectRecentTurns(String threadId, int maxTurns) {
        List<EventRecord> all = repo.events(threadId);
        List<List<EventRecord>> turns = new ArrayList<>();
        List<EventRecord> current = new ArrayList<>();
        for (EventRecord e : all) {
            if ("TURN_STARTED".equals(e.type()) && !current.isEmpty()) {
                turns.add(current);
                current = new ArrayList<>();
            }
            current.add(e);
        }
        if (!current.isEmpty()) {
            turns.add(current);
        }
        int from = Math.max(0, turns.size() - maxTurns);
        List<EventRecord> projected = new ArrayList<>();
        for (int i = from; i < turns.size(); i++) {
            projected.addAll(turns.get(i));
        }
        return projected;
    }
}