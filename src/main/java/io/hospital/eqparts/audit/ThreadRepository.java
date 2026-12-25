package io.hospital.eqparts.audit;

import io.hospital.eqparts.agent.AgentThreadRecord;
import io.hospital.eqparts.agent.EventRecord;
import io.hospital.eqparts.domain.AgentMode;
import io.hospital.eqparts.domain.ThreadStatus;

import java.util.List;

/**
 * 线程账存储契约（plan.md §2 audit 模块）。
 *
 * <p>Task 8 先给内存实现（单机测试与竖切用），Task 9 落 SQLite：
 * WAL 模式 + 单写线程 + 六表（线程 / 事件 / 工具调用账 / 草稿 / 幂等键 / 审计链）。
 *
 * <p>核心纪律：
 * <ul>
 *   <li>{@link #updateIfStatus} 是 compare-and-set：并发两次迁移只有一次成功
 *       （spec.md §11 updateIf 语义 —— 同一工单重复递交不产生第二张调拨单）；</li>
 *   <li>{@link #appendEvent} 是 append-only：旧事件永不改写，
 *       seq 按 threadId 单调递增（工具调用先于其结果落盘）。</li>
 * </ul>
 */
public interface ThreadRepository {

    AgentThreadRecord createThread(String threadId, String woNo, String assetNo, AgentMode mode);

    AgentThreadRecord loadThread(String threadId);

    List<AgentThreadRecord> listThreads();

    /**
     * CAS 状态迁移：当前状态等于 {@code expect} 才迁移到 {@code next} 并落草稿 JSON。
     *
     * @return true = 本次调用完成了迁移；false = 状态已被别的调用移走（并发落败方）
     */
    boolean updateIfStatus(String threadId, ThreadStatus expect, ThreadStatus next, String draftJson);

    /** 切换线程模式（查 / 起草 / 递交），留事件由调用方负责。 */
    void setMode(String threadId, AgentMode mode);

    /** append-only 写一行事件，返回分配的单调 seq。 */
    long appendEvent(String threadId, String type, String payload);

    /** 按 seq 升序取某线程全部事件（回放用）。 */
    List<EventRecord> events(String threadId);

    /** 从某 seq 之后取事件（断点续放用，Task 29）。 */
    List<EventRecord> eventsFrom(String threadId, long afterSeq);

    /**
     * 事件裁剪（Task 40）：物理删除指定 seq 的事件 + 重建审计链（SQLite 实现）；
     * 返回删除条数。调用方负责留 THREAD_TRIMMED 裁剪记录。
     */
    int trimEvents(String threadId, java.util.Collection<Long> deleteSeqs);

    // ------------------------------------------------------------------
    // 草稿版本链（Task 27）：每次重新起草生成新版本（v1 → v2 → v3），
    // 保留每版条目与逐条确认痕迹；版本动作 append-only 留痕，历史不被改写。
    // ------------------------------------------------------------------

    /** 一个草稿版本。 */
    record DraftVersion(int version, String draftJson, String savedAt, boolean invalidated) {
    }

    /** 下一个版本号（当前最大 + 1；无版本时 = 1）。 */
    int nextDraftVersion(String threadId);

    /** 落一个草稿版本（不覆盖历史）。 */
    void saveDraftVersion(String threadId, int version, String draftJson);

    /** 作废某版本（撤回时调用；历史保留，只标 invalidated）。 */
    void invalidateDraftVersion(String threadId, int version);

    /** 某线程的全部版本（按版本号升序，含已作废）。 */
    List<DraftVersion> listDraftVersions(String threadId);

    /** 取某版本；不存在返回 null。 */
    DraftVersion loadDraftVersion(String threadId, int version);
}