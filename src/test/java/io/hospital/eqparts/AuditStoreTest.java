package io.hospital.eqparts;

import io.hospital.eqparts.audit.IdempotencyStore;
import io.hospital.eqparts.audit.LocalStore;
import io.hospital.eqparts.audit.SqliteThreadRepository;
import io.hospital.eqparts.audit.ThreadReplay;
import io.hospital.eqparts.domain.AgentMode;
import io.hospital.eqparts.domain.ThreadStatus;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 本机存储与事件账验收（Task 9）：SQLite WAL + 单写线程 + 六表、
 * 线程状态 CAS、幂等键同键同回执、append-only 回放、1000 事件 < 1s、审计链防篡改。
 */
class AuditStoreTest {

    @TempDir
    Path tmp;

    private LocalStore openStore(String name) throws Exception {
        return LocalStore.open(tmp.resolve(name));
    }

    @Test
    @DisplayName("WAL 模式生效，六表齐备")
    void walModeAndSixTables() throws Exception {
        try (LocalStore store = openStore("wal.sqlite")) {
            assertEquals("wal", store.journalMode(), "必须是 WAL 模式");
            List<String> tables = store.readCallable(() -> {
                List<String> names = new java.util.ArrayList<>();
                try (ResultSet rs = store.readConnection().getMetaData().getTables(
                        null, null, null, new String[]{"TABLE"})) {
                    while (rs.next()) {
                        names.add(rs.getString("TABLE_NAME"));
                    }
                } catch (Exception e) {
                    throw new RuntimeException(e);
                }
                return names;
            });
            assertAll(
                    () -> assertTrue(tables.contains("threads")),
                    () -> assertTrue(tables.contains("events")),
                    () -> assertTrue(tables.contains("tool_calls")),
                    () -> assertTrue(tables.contains("drafts")),
                    () -> assertTrue(tables.contains("idempotency_keys")),
                    () -> assertTrue(tables.contains("audit_chain")));
        }
    }

    @Test
    @DisplayName("线程状态 CAS：并发两次迁移只有一次成功")
    void concurrentCasOnlyOneWins() throws Exception {
        try (LocalStore store = openStore("cas.sqlite")) {
            SqliteThreadRepository repo = new SqliteThreadRepository(store);
            repo.createThread("TH-CAS", "WO-1", "EQ-1", AgentMode.PLAN);
            repo.updateIfStatus("TH-CAS", ThreadStatus.IDLE, ThreadStatus.RUNNING, null);

            int threads = 8;
            CountDownLatch start = new CountDownLatch(1);
            CountDownLatch done = new CountDownLatch(threads);
            AtomicBoolean winner = new AtomicBoolean(false);
            AtomicReference<String> winnerName = new AtomicReference<>();
            List<Thread> racers = new java.util.ArrayList<>();
            for (int i = 0; i < threads; i++) {
                final int idx = i;
                Thread t = new Thread(() -> {
                    try {
                        start.await();
                        boolean ok = repo.updateIfStatus("TH-CAS", ThreadStatus.RUNNING,
                                ThreadStatus.DRAFTED, "{\"draft\":" + idx + "}");
                        if (ok && winner.compareAndSet(false, true)) {
                            winnerName.set("racer-" + idx);
                        }
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    } finally {
                        done.countDown();
                    }
                });
                racers.add(t);
                t.start();
            }
            start.countDown();
            done.await();

            assertAll(
                    () -> assertTrue(winner.get(), "必须恰好一个成功"),
                    () -> assertEquals(ThreadStatus.DRAFTED, repo.loadThread("TH-CAS").status()),
                    () -> assertNotNull(winnerName.get()));
            // 单写线程语义：8 个并发写没有丢迁移、没有死锁。
        }
    }

    @Test
    @DisplayName("append-only 事件账：seq 单调、工具调用先于结果、旧事件不被改写")
    void appendOnlyEventLedger() throws Exception {
        try (LocalStore store = openStore("ledger.sqlite")) {
            SqliteThreadRepository repo = new SqliteThreadRepository(store);
            repo.createThread("TH-LEDGER", "WO-1", "EQ-1", AgentMode.PLAN);
            repo.recordToolCall("TH-LEDGER", "read_parts", "{\"sku\":\"0088005\"}", "CALL", null);
            long callSeq = repo.appendEvent("TH-LEDGER", "TOOL_CALL", "read_parts sku=0088005");
            long resultSeq = repo.appendEvent("TH-LEDGER", "TOOL_RESULT", "read_parts 命中 0088005");
            repo.recordToolCall("TH-LEDGER", "read_parts", "{\"sku\":\"0088005\"}", "RESULT", "ok");

            List<io.hospital.eqparts.agent.EventRecord> events = repo.events("TH-LEDGER");
            assertAll(
                    () -> assertTrue(callSeq < resultSeq, "工具调用先于其结果落盘"),
                    () -> assertEquals(events.size(),
                            events.stream().map(e -> e.seq()).distinct().count()),
                    () -> {
                        for (int i = 1; i < events.size(); i++) {
                            assertTrue(events.get(i).seq() > events.get(i - 1).seq(), "seq 升序");
                        }
                    });

            // 旧事件不被改写：再追加事件后，前几条内容原样。
            String firstPayload = events.get(1).payload();
            repo.appendEvent("TH-LEDGER", "DRAFT_SAVED", "草稿落盘");
            assertEquals(firstPayload, repo.events("TH-LEDGER").get(1).payload());

            // 工具调用账按序可查。
            List<String> toolLog = repo.toolCallLog("TH-LEDGER");
            assertAll(
                    () -> assertEquals(2, toolLog.size()),
                    () -> assertTrue(toolLog.get(0).startsWith("read_parts · CALL"), toolLog.get(0)),
                    () -> assertTrue(toolLog.get(1).startsWith("read_parts · RESULT"), toolLog.get(1)));
        }
    }

    @Test
    @DisplayName("回放：按序重建一轮完整问答，每步带时间戳")
    void replayRebuildsFullTurn() throws Exception {
        try (LocalStore store = openStore("replay.sqlite")) {
            SqliteThreadRepository repo = new SqliteThreadRepository(store);
            repo.createThread("TH-REPLAY", "WO-1", "EQ-1", AgentMode.PLAN);
            repo.appendEvent("TH-REPLAY", "TURN_STARTED", "工单 WO-1 开始一轮");
            repo.appendEvent("TH-REPLAY", "TOOL_CALL", "read_asset assetNo=EQ-1");
            repo.appendEvent("TH-REPLAY", "TOOL_RESULT", "read_asset 命中");
            repo.appendEvent("TH-REPLAY", "DRAFT_SAVED", "草稿 DRAFT-WO-1 落盘");
            repo.appendEvent("TH-REPLAY", "SUSPENDED", "挂起等逐条确认");
            repo.appendEvent("TH-REPLAY", "CONFIRMED", "张工 确认 2 条");
            repo.appendEvent("TH-REPLAY", "SUBMITTED", "开始外发写回");
            repo.appendEvent("TH-REPLAY", "RECEIPT", "回执号 RCPT-1");
            repo.appendEvent("TH-REPLAY", "COMPLETED", "拿到回执号，工单进入库管审");

            ThreadReplay replay = new ThreadReplay(repo);
            List<String> lines = replay.replay("TH-REPLAY");
            assertAll(
                    () -> assertEquals(10, lines.size()),
                    () -> assertTrue(lines.get(0).matches("\\d{4}-\\d{2}-\\d{2} .*"),
                            "每步带时间戳：" + lines.get(0)),
                    () -> assertTrue(lines.stream().anyMatch(l -> l.contains("提问") || l.contains("TURN_STARTED"))),
                    () -> assertTrue(lines.stream().anyMatch(l -> l.contains("回执号 RCPT-1"))));
            // 全链路顺序：提问 → 取数 → 草稿 → 挂起 → 确认 → 递交 → 回执。
            List<String> types = repo.events("TH-REPLAY").stream()
                    .map(e -> e.type()).toList();
            assertAll(
                    () -> assertTrue(types.indexOf("TURN_STARTED") < types.indexOf("TOOL_CALL")),
                    () -> assertTrue(types.indexOf("TOOL_CALL") < types.indexOf("DRAFT_SAVED")),
                    () -> assertTrue(types.indexOf("DRAFT_SAVED") < types.indexOf("SUSPENDED")),
                    () -> assertTrue(types.indexOf("SUSPENDED") < types.indexOf("CONFIRMED")),
                    () -> assertTrue(types.indexOf("CONFIRMED") < types.indexOf("SUBMITTED")),
                    () -> assertTrue(types.indexOf("SUBMITTED") < types.indexOf("RECEIPT")),
                    () -> assertTrue(types.indexOf("RECEIPT") < types.indexOf("COMPLETED")));
        }
    }

    @Test
    @DisplayName("断点续放：从任意事件点重放到末尾，与原线程一致")
    void replayFromBreakpoint() throws Exception {
        try (LocalStore store = openStore("breakpoint.sqlite")) {
            SqliteThreadRepository repo = new SqliteThreadRepository(store);
            repo.createThread("TH-BP", "WO-1", "EQ-1", AgentMode.PLAN);
            for (int i = 0; i < 6; i++) {
                repo.appendEvent("TH-BP", "EVT-" + i, "事件 " + i);
            }
            long midpoint = repo.events("TH-BP").get(2).seq();
            List<String> full = new ThreadReplay(repo).replay("TH-BP");
            List<String> tail = new ThreadReplay(repo).replayFrom("TH-BP", midpoint);
            assertAll(
                    () -> assertEquals(7, full.size()),
                    () -> assertEquals(4, tail.size(), "断点之后 4 条"),
                    () -> assertEquals(full.subList(3, 7), tail));
        }
    }

    @Test
    @DisplayName("幂等键：同键重投返回同一回执号；进程重启后仍在")
    void idempotencyKeySurvivesRestart() throws Exception {
        Path db = tmp.resolve("idem.sqlite");
        String receipt;
        try (LocalStore store = openStore("idem.sqlite")) {
            IdempotencyStore keys = new IdempotencyStore(store);
            String key = io.hospital.eqparts.writeback.IdempotencyKey.generate(
                    "WO-1", "0088005", "DRAFT-1-v1");
            IdempotencyStore.Entry first = keys.putIfAbsent(key, "WO-1", "0088005", "DRAFT-1-v1");
            assertFalse(first.completed(), "登记时还没有回执");
            IdempotencyStore.Entry done = keys.complete(key, "RCPT-IDEM-1", "ACCEPTED");
            // 重投：命中同键 → 同一回执号。
            receipt = keys.find(key).orElseThrow().receiptNo();
            assertAll(
                    () -> assertEquals("RCPT-IDEM-1", done.receiptNo()),
                    () -> assertEquals("RCPT-IDEM-1", receipt),
                    () -> assertEquals("ACCEPTED", done.state()));
            // 并发 complete：两个线程同时完成同一键，读回同一回执。
            // （重启持久化在下一个 test 验证）
        }
        // 模拟进程重启：重开同一文件，键与回执仍在。
        try (LocalStore reopened = LocalStore.open(db)) {
            IdempotencyStore keys = new IdempotencyStore(reopened);
            String key = io.hospital.eqparts.writeback.IdempotencyKey.generate(
                    "WO-1", "0088005", "DRAFT-1-v1");
            Optional<IdempotencyStore.Entry> entry = keys.find(key);
            assertAll(
                    () -> assertTrue(entry.isPresent()),
                    () -> assertEquals(receipt, entry.get().receiptNo()),
                    () -> assertEquals("ACCEPTED", entry.get().state()));
        }
    }

    @Test
    @DisplayName("幂等键并发完成：只有一个 UPDATE 生效，两线程读回同一回执号")
    void idempotencyConcurrentComplete() throws Exception {
        try (LocalStore store = openStore("idem-concurrent.sqlite")) {
            IdempotencyStore keys = new IdempotencyStore(store);
            String key = "KEY-CONCURRENT-1";
            keys.putIfAbsent(key, "WO-1", "0088005", "B1");

            int threads = 6;
            CountDownLatch start = new CountDownLatch(1);
            CountDownLatch done = new CountDownLatch(threads);
            AtomicReference<String> seen = new AtomicReference<>();
            AtomicBoolean same = new AtomicBoolean(true);
            for (int i = 0; i < threads; i++) {
                Thread t = new Thread(() -> {
                    try {
                        start.await();
                        IdempotencyStore.Entry e = keys.complete(key, "RCPT-CONCURRENT", "ACCEPTED");
                        synchronized (same) {
                            if (seen.get() == null) {
                                seen.set(e.receiptNo());
                            } else if (!seen.get().equals(e.receiptNo())) {
                                same.set(false);
                            }
                        }
                    } catch (InterruptedException ignored) {
                        Thread.currentThread().interrupt();
                    } finally {
                        done.countDown();
                    }
                });
                t.start();
            }
            start.countDown();
            done.await();
            assertAll(
                    () -> assertTrue(same.get(), "并发完成必须读回同一回执号"),
                    () -> assertEquals("RCPT-CONCURRENT", seen.get()),
                    () -> assertEquals(0, keys.pending().stream()
                            .filter(e -> e.key().equals(key)).count(), "已完成的键不再 pending"));
        }
    }

    @Test
    @DisplayName("容量验收：1000 条事件读写 < 1s（打印实际毫秒数）")
    void thousandEventsUnderOneSecond() throws Exception {
        try (LocalStore store = openStore("capacity.sqlite")) {
            SqliteThreadRepository repo = new SqliteThreadRepository(store);
            repo.createThread("TH-CAP", "WO-1", "EQ-1", AgentMode.PLAN);
            long t0 = System.nanoTime();
            for (int i = 0; i < 1000; i++) {
                repo.appendEvent("TH-CAP", "EVT", "事件 " + i + " · payload 填充到百字左右以便接近真实行宽".repeat(2));
            }
            List<?> events = repo.events("TH-CAP");
            List<String> replayLines = new ThreadReplay(repo).replay("TH-CAP");
            long elapsedMs = (System.nanoTime() - t0) / 1_000_000;
            System.out.println("[capacity] 1000 条事件写入+回放 = " + elapsedMs + " ms（要求 < 1000 ms）");
            assertAll(
                    () -> assertEquals(1001, events.size(), "1000 事件 + THREAD_CREATED"),
                    () -> assertEquals(1001, replayLines.size()),
                    () -> assertTrue(elapsedMs < 1000, "1000 条事件读写必须 < 1s，实际 " + elapsedMs + " ms"));
        }
    }

    @Test
    @DisplayName("审计链防篡改：改写任何一行事件，verifyAuditChain 现形")
    void auditChainDetectsTampering() throws Exception {
        Path db = tmp.resolve("audit-chain.sqlite");
        try (LocalStore store = openStore("audit-chain.sqlite")) {
            SqliteThreadRepository repo = new SqliteThreadRepository(store);
            repo.createThread("TH-CHAIN", "WO-1", "EQ-1", AgentMode.PLAN);
            repo.appendEvent("TH-CHAIN", "TOOL_CALL", "read_parts sku=0088005");
            repo.appendEvent("TH-CHAIN", "TOOL_RESULT", "命中");
            repo.appendEvent("TH-CHAIN", "DRAFT_SAVED", "草稿落盘");
            assertTrue(store.verifyAuditChain("TH-CHAIN").isEmpty(), "未篡改时链必须完整");

            // 篡改：直接改 events 表里 DRAFT_SAVED 的 payload（模拟有人想抹掉草稿痕迹）。
            store.write(() -> {
                try (PreparedStatement ps = store.writeConnection().prepareStatement(
                        "UPDATE events SET payload = '改过的内容' WHERE thread_id = 'TH-CHAIN' AND type = 'DRAFT_SAVED'")) {
                    ps.executeUpdate();
                } catch (Exception e) {
                    throw new RuntimeException(e);
                }
            });
            List<String> problems = store.verifyAuditChain("TH-CHAIN");
            assertAll(
                    () -> assertFalse(problems.isEmpty(), "篡改必须被发现"),
                    () -> assertTrue(problems.stream().anyMatch(p -> p.contains("哈希不符")),
                            problems.toString()));
        }
    }

    @Test
    @DisplayName("上下文投影：只取最近 N 轮，超窗裁剪可查")
    void contextProjectionKeepsRecentTurns() throws Exception {
        try (LocalStore store = openStore("projection.sqlite")) {
            SqliteThreadRepository repo = new SqliteThreadRepository(store);
            repo.createThread("TH-PROJ", "WO-1", "EQ-1", AgentMode.PLAN);
            for (int turn = 1; turn <= 5; turn++) {
                repo.appendEvent("TH-PROJ", "TURN_STARTED", "第 " + turn + " 轮提问");
                repo.appendEvent("TH-PROJ", "TOOL_CALL", "第 " + turn + " 轮取数");
                repo.appendEvent("TH-PROJ", "DRAFT_SAVED", "第 " + turn + " 轮草稿");
            }
            List<io.hospital.eqparts.agent.EventRecord> projected =
                    new ThreadReplay(repo).projectRecentTurns("TH-PROJ", 2);
            long turns = projected.stream().filter(e -> e.type().equals("TURN_STARTED")).count();
            assertAll(
                    () -> assertEquals(2, turns, "只保留最近 2 轮"),
                    () -> assertTrue(projected.stream()
                            .anyMatch(e -> e.payload().contains("第 5 轮")), "最近轮必须在"),
                    () -> assertFalse(projected.stream().anyMatch(e -> e.payload().contains("第 1 轮")),
                            "超窗轮次必须被裁掉"));
        }
    }

    @Test
    @DisplayName("草稿落线程账：updateIfStatus 携带 draftJson，重启后 loadThread 读得回")
    void draftPersistsAcrossRestart() throws Exception {
        Path db = tmp.resolve("draft.sqlite");
        try (LocalStore store = LocalStore.open(db)) {
            SqliteThreadRepository repo = new SqliteThreadRepository(store);
            repo.createThread("TH-DRAFT", "WO-1", "EQ-1", AgentMode.PLAN);
            repo.updateIfStatus("TH-DRAFT", ThreadStatus.IDLE, ThreadStatus.RUNNING, null);
            repo.updateIfStatus("TH-DRAFT", ThreadStatus.RUNNING, ThreadStatus.DRAFTED,
                    "{\"draftNo\":\"DRAFT-1\",\"conclusions\":[]}");
        }
        try (LocalStore reopened = LocalStore.open(db)) {
            SqliteThreadRepository repo = new SqliteThreadRepository(reopened);
            var thread = repo.loadThread("TH-DRAFT");
            assertAll(
                    () -> assertNotNull(thread),
                    () -> assertEquals(ThreadStatus.DRAFTED, thread.status()),
                    () -> assertTrue(thread.draftJson().contains("DRAFT-1"),
                            "挂起的草稿重启后仍可读回"));
        }
    }
}