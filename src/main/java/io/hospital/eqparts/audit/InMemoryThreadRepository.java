package io.hospital.eqparts.audit;

import io.hospital.eqparts.agent.AgentThreadRecord;
import io.hospital.eqparts.agent.EventRecord;
import io.hospital.eqparts.domain.AgentMode;
import io.hospital.eqparts.domain.ThreadStatus;

import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 线程账的内存实现（Task 8）：单机测试与竖切用；Task 9 的 SQLite 实现落同一契约。
 *
 * <p>CAS 与 append-only 语义在此即成立：updateIfStatus 在 compute 内判定，
 * 并发两次迁移只有一次成功；appendEvent 按 threadId 分配单调 seq，旧事件不改写。
 */
public final class InMemoryThreadRepository implements ThreadRepository {

    private static final DateTimeFormatter STAMP = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");

    private final Map<String, AgentThreadRecord> threads = new ConcurrentHashMap<>();
    private final Map<String, List<EventRecord>> events = new ConcurrentHashMap<>();
    private final Map<String, AtomicLong> seqs = new ConcurrentHashMap<>();

    @Override
    public AgentThreadRecord createThread(String threadId, String woNo, String assetNo, AgentMode mode) {
        String now = LocalDateTime.now().format(STAMP);
        AgentThreadRecord record = new AgentThreadRecord(
                threadId, woNo, assetNo, ThreadStatus.IDLE, mode, null, now, now);
        AgentThreadRecord previous = threads.putIfAbsent(threadId, record);
        if (previous != null) {
            throw new IllegalStateException("线程已存在：" + threadId);
        }
        events.computeIfAbsent(threadId, k -> new ArrayList<>());
        seqs.computeIfAbsent(threadId, k -> new AtomicLong());
        appendEvent(threadId, "THREAD_CREATED", "工单 " + woNo + " / 资产 " + assetNo + " / 模式 " + mode.zh());
        return record;
    }

    @Override
    public AgentThreadRecord loadThread(String threadId) {
        return threads.get(threadId);
    }

    @Override
    public List<AgentThreadRecord> listThreads() {
        List<AgentThreadRecord> list = new ArrayList<>(threads.values());
        list.sort(Comparator.comparing(AgentThreadRecord::createdAt));
        return list;
    }

    @Override
    public synchronized boolean updateIfStatus(
            String threadId, ThreadStatus expect, ThreadStatus next, String draftJson) {
        AgentThreadRecord current = threads.get(threadId);
        if (current == null || current.status() != expect) {
            return false;
        }
        threads.put(threadId, new AgentThreadRecord(
                current.threadId(), current.woNo(), current.assetNo(), next, current.mode(),
                draftJson == null ? current.draftJson() : draftJson,
                current.createdAt(), LocalDateTime.now().format(STAMP)));
        return true;
    }

    @Override
    public synchronized void setMode(String threadId, AgentMode mode) {
        AgentThreadRecord current = threads.get(threadId);
        if (current == null) {
            throw new IllegalArgumentException("线程不存在：" + threadId);
        }
        threads.put(threadId, new AgentThreadRecord(
                current.threadId(), current.woNo(), current.assetNo(), current.status(), mode,
                current.draftJson(), current.createdAt(), LocalDateTime.now().format(STAMP)));
    }

    @Override
    public long appendEvent(String threadId, String type, String payload) {
        long seq = seqs.computeIfAbsent(threadId, k -> new AtomicLong()).incrementAndGet();
        EventRecord event = new EventRecord(threadId, seq, type, payload,
                LocalDateTime.now().format(STAMP));
        events.computeIfAbsent(threadId, k -> new ArrayList<>()).add(event);
        return seq;
    }

    @Override
    public List<EventRecord> events(String threadId) {
        return eventsFrom(threadId, 0);
    }

    @Override
    public List<EventRecord> eventsFrom(String threadId, long afterSeq) {
        List<EventRecord> all = events.getOrDefault(threadId, List.of());
        synchronized (all) {
            return all.stream()
                    .filter(e -> e.seq() > afterSeq)
                    .sorted(Comparator.comparingLong(EventRecord::seq))
                    .toList();
        }
    }

    @Override
    public synchronized int trimEvents(String threadId, java.util.Collection<Long> deleteSeqs) {
        List<EventRecord> all = events.get(threadId);
        if (all == null || deleteSeqs == null || deleteSeqs.isEmpty()) {
            return 0;
        }
        int before = all.size();
        all.removeIf(e -> deleteSeqs.contains(e.seq()));
        return before - all.size();
    }

    // ---- 草稿版本链（Task 27，内存实现） ----

    private final Map<String, List<DraftVersion>> draftVersions = new ConcurrentHashMap<>();

    @Override
    public synchronized int nextDraftVersion(String threadId) {
        List<DraftVersion> versions = draftVersions.get(threadId);
        return versions == null || versions.isEmpty() ? 1
                : versions.stream().mapToInt(DraftVersion::version).max().getAsInt() + 1;
    }

    @Override
    public synchronized void saveDraftVersion(String threadId, int version, String draftJson) {
        draftVersions.computeIfAbsent(threadId, k -> new ArrayList<>())
                .add(new DraftVersion(version, draftJson,
                        LocalDateTime.now().format(STAMP), false));
    }

    @Override
    public synchronized void invalidateDraftVersion(String threadId, int version) {
        List<DraftVersion> versions = draftVersions.get(threadId);
        if (versions == null) {
            return;
        }
        for (int i = 0; i < versions.size(); i++) {
            DraftVersion v = versions.get(i);
            if (v.version() == version) {
                versions.set(i, new DraftVersion(v.version(), v.draftJson(), v.savedAt(), true));
            }
        }
    }

    @Override
    public synchronized List<DraftVersion> listDraftVersions(String threadId) {
        return List.copyOf(draftVersions.getOrDefault(threadId, List.of()));
    }

    @Override
    public synchronized DraftVersion loadDraftVersion(String threadId, int version) {
        return draftVersions.getOrDefault(threadId, List.of()).stream()
                .filter(v -> v.version() == version).findFirst().orElse(null);
    }
}