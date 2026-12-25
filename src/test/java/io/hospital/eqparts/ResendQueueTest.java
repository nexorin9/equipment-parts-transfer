package io.hospital.eqparts;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import io.hospital.eqparts.audit.IdempotencyStore;
import io.hospital.eqparts.audit.LocalStore;
import io.hospital.eqparts.domain.SourceRef;
import io.hospital.eqparts.writeback.DispatchRequest;
import io.hospital.eqparts.writeback.DispatchRequestClient;
import io.hospital.eqparts.writeback.IdempotencyKey;
import io.hospital.eqparts.writeback.PendingNotifier;
import io.hospital.eqparts.writeback.PendingWritebackStore;
import io.hospital.eqparts.writeback.ReconciliationView;
import io.hospital.eqparts.writeback.ResendQueue;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * pending_writeback 补发队列 + 对账视图验收（Task 39，writeback v4）：
 * 补发成功取回同回执号 / 补发仍失败保留队列 / 三类差异各一例 + CSV 导出 /
 * 进程重启后队列仍在。协议替身只在 src/test 下。
 */
class ResendQueueTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private Path tmp;

    @BeforeEach
    void setUp() throws IOException {
        tmp = Files.createTempDirectory("resend-");
    }

    private static DispatchRequest sampleRequest() {
        return new DispatchRequest("WO-R-001", "EQ-R-001",
                List.of(new DispatchRequest.Item("0088005", 1, "城东库", "保内",
                        List.of(SourceRef.fileCell("库存导出.xlsx", null, 3, "在库量", "2")))),
                "补发测试单");
    }

    @Test
    @DisplayName("补发成功取回同回执号：首次 5xx 落队列 → 按原幂等键重投 → 出队 + 同一回执号")
    void resendSucceedsAndRecoversSameReceipt() throws Exception {
        AtomicInteger posts = new AtomicInteger();
        AtomicReference<String> firstKey = new AtomicReference<>();
        AtomicReference<String> resendKey = new AtomicReference<>();
        // 替身：前 4 次（首次 + 3 重试）503；第 5 次（补发）200 回执。
        HttpServer itsm = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        itsm.createContext("/api/v1/work-orders/", ex -> {
            int n = posts.incrementAndGet();
            String key = ex.getRequestHeaders().getFirst("Idempotency-Key");
            if (n <= 4) {
                ex.sendResponseHeaders(503, -1);
                ex.close();
                return;
            }
            resendKey.set(key);
            byte[] bytes = """
                    {"receiptNo":"RCPT-R-SAME","acceptedAt":"2026-12-20 15:00:00","state":"ACCEPTED"}
                    """.getBytes(StandardCharsets.UTF_8);
            ex.sendResponseHeaders(201, bytes.length);
            try (var os = ex.getResponseBody()) {
                os.write(bytes);
            }
        });
        itsm.start();
        Path db = tmp.resolve("resend.sqlite");
        try (LocalStore store = LocalStore.open(db)) {
            IdempotencyStore keys = new IdempotencyStore(store);
            PendingWritebackStore pending = new PendingWritebackStore(store);
            DispatchRequestClient client = new DispatchRequestClient(
                    new DispatchRequestClient.ClientConfig(
                            "http://127.0.0.1:" + itsm.getAddress().getPort() + "/",
                            "T", 3000, 3),
                    keys, pending, PendingNotifier.NOOP, null,
                    java.net.http.HttpClient.newHttpClient());

            // 首次递交：5xx 达重试上限 → 落补发队列（含原始请求体与幂等键）。
            DispatchRequestClient.SubmitResult first =
                    client.submit(sampleRequest(), "DRAFT-R-v1", "张工");
            assertFalse(first.ok());
            assertTrue(first.pendingWriteback());
            String originalKey = IdempotencyKey.generateForDispatch(
                    "WO-R-001", List.of("0088005"), "DRAFT-R-v1");
            firstKey.set(originalKey);
            assertAll(
                    () -> assertEquals(1, pending.count(), "失败达上限 → 落队列"),
                    () -> assertTrue(pending.find(originalKey).isPresent()),
                    () -> assertEquals(originalKey,
                            pending.find(originalKey).orElseThrow().idemKey(),
                            "队列含幂等键"),
                    () -> assertTrue(pending.find(originalKey).orElseThrow().requestBody()
                            .contains("0088005"), "队列含原始请求体"),
                    () -> assertNotNull(pending.find(originalKey).orElseThrow().lastError(),
                            "队列含最后错误"));

            // 补发：按原幂等键重投 → 命中取回同一回执号 → 出队。
            ResendQueue.ResendReport report =
                    ResendQueue.flush(pending, client, PendingNotifier.NOOP, "补发手");
            assertAll(
                    () -> assertEquals(1, report.succeeded()),
                    () -> assertEquals(0, report.stillPending()),
                    () -> assertEquals(0, pending.count(), "补发成功 → 出队"),
                    () -> assertTrue(report.details().stream()
                            .anyMatch(d -> d.contains("RCPT-R-SAME")), report.details().toString()),
                    () -> assertEquals(originalKey, resendKey.get(),
                            "补发沿用原幂等键（对端收到的键与首次一致）"),
                    () -> assertEquals("RCPT-R-SAME",
                            keys.find(originalKey).orElseThrow().receiptNo(),
                            "回执号回写幂等键表"),
                    () -> assertTrue(keys.find(originalKey).orElseThrow().completed()));
        } finally {
            itsm.stop(0);
        }
    }

    @Test
    @DisplayName("补发仍失败保留队列：尝试次数 +1、最后错误更新、托盘提示待补发条数")
    void resendStillFailsKeepsQueue() throws Exception {
        HttpServer itsm = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        itsm.createContext("/api/v1/work-orders/", ex -> {
            ex.sendResponseHeaders(503, -1);
            ex.close();
        });
        itsm.start();
        try (LocalStore store = LocalStore.open(tmp.resolve("resend-fail.sqlite"))) {
            IdempotencyStore keys = new IdempotencyStore(store);
            PendingWritebackStore pending = new PendingWritebackStore(store);
            List<Integer> trayCounts = new ArrayList<>();
            DispatchRequestClient client = new DispatchRequestClient(
                    new DispatchRequestClient.ClientConfig(
                            "http://127.0.0.1:" + itsm.getAddress().getPort() + "/",
                            "T", 3000, 0),  // maxRetries=0：快速落队列
                    keys, pending,
                    (count, detail) -> trayCounts.add(count), null,
                    java.net.http.HttpClient.newHttpClient());

            client.submit(sampleRequest(), "DRAFT-R-v2", "张工");
            assertEquals(1, pending.count());
            String key = IdempotencyKey.generateForDispatch(
                    "WO-R-001", List.of("0088005"), "DRAFT-R-v2");
            int attemptsBefore = pending.find(key).orElseThrow().attempts();

            ResendQueue.ResendReport report =
                    ResendQueue.flush(pending, client, PendingNotifier.NOOP, "补发手");
            PendingWritebackStore.PendingEntry after = pending.find(key).orElseThrow();
            assertAll(
                    () -> assertEquals(0, report.succeeded()),
                    () -> assertEquals(1, report.stillPending()),
                    () -> assertEquals(1, pending.count(), "仍失败 → 保留队列"),
                    () -> assertEquals(attemptsBefore + 1, after.attempts(), "尝试次数 +1"),
                    () -> assertNotNull(after.lastError()),
                    () -> assertTrue(trayCounts.stream().anyMatch(c -> c >= 1),
                            "托盘提示待补发条数：" + trayCounts));
        } finally {
            itsm.stop(0);
        }
    }

    @Test
    @DisplayName("对账视图：三类差异各一例（本地有对端无 / 对端有本地无 / 状态不一致）+ CSV 导出")
    void reconciliationShowsThreeDifferenceKinds() throws Exception {
        // 本地递交记录（幂等键表口径）。
        List<IdempotencyStore.Entry> local = List.of(
                // 1) 本地已受理且对端也有且一致 → 无差异。
                new IdempotencyStore.Entry("k1", "WO-1", "0088005", "DRAFT-1-v1",
                        "RCPT-1", "ACCEPTED", "t", "t"),
                // 2) 本地有、对端无 → LOCAL_ONLY。
                new IdempotencyStore.Entry("k2", "WO-2", "0088006", "DRAFT-2-v1",
                        null, "PENDING", "t", "t"),
                // 3) 两边都有但状态不一致 → STATE_MISMATCH。
                new IdempotencyStore.Entry("k3", "WO-3", "0088007", "DRAFT-3-v1",
                        "RCPT-3", "ACCEPTED", "t", "t"));
        List<ReconciliationView.RemoteReceipt> remote = List.of(
                new ReconciliationView.RemoteReceipt("WO-1", "0088005", "DRAFT-1-v1",
                        "k1", "RCPT-1", "ACCEPTED"),
                // 4) 对端有、本地无 → REMOTE_ONLY。
                new ReconciliationView.RemoteReceipt("WO-4", "0088008", "DRAFT-4-v1",
                        "k4", "RCPT-4", "ACCEPTED"),
                // 3') 对端 REJECTED vs 本地 ACCEPTED → STATE_MISMATCH。
                new ReconciliationView.RemoteReceipt("WO-3", "0088007", "DRAFT-3-v1",
                        "k3", "RCPT-3", "REJECTED"));

        List<ReconciliationView.Difference> diffs =
                ReconciliationView.reconcile(local, remote);
        assertAll(
                () -> assertEquals(3, diffs.size(), "三类差异各一例（一致的那条不列）"),
                () -> assertTrue(diffs.stream().anyMatch(d -> d.type().equals("LOCAL_ONLY")
                        && d.woNo().equals("WO-2")), "本地有对端无"),
                () -> assertTrue(diffs.stream().anyMatch(d -> d.type().equals("REMOTE_ONLY")
                        && d.woNo().equals("WO-4")), "对端有本地无"),
                () -> assertTrue(diffs.stream().anyMatch(d -> d.type().equals("STATE_MISMATCH")
                        && d.woNo().equals("WO-3") && d.localState().equals("ACCEPTED")
                        && d.remoteState().equals("REJECTED")), "状态不一致"),
                () -> assertTrue(diffs.stream().allMatch(d -> !d.typeZh().isBlank())));

        // CSV 导出：表头 + 三行差异 + 中文类型说明。
        String csv = ReconciliationView.toCsv(diffs);
        Path file = tmp.resolve("reconcile.csv");
        ReconciliationView.exportCsv(file, diffs);
        String onDisk = Files.readString(file, StandardCharsets.UTF_8);
        assertAll(
                () -> assertTrue(csv.startsWith("差异类型,类型说明,工单号"), csv.substring(0, 40)),
                () -> assertTrue(csv.contains("本地有对端无")),
                () -> assertTrue(csv.contains("对端有本地无")),
                () -> assertTrue(csv.contains("状态不一致")),
                () -> assertEquals(csv, onDisk, "CSV 落盘与导出一致"));
    }

    @Test
    @DisplayName("进程重启后队列仍在：SQLite 持久化（关库重开，请求体与幂等键完好）")
    void queueSurvivesRestart() throws Exception {
        Path db = tmp.resolve("restart.sqlite");
        String key;
        // 与队列字段一致的请求体（woNo/sku 对齐，真实系统口径）。
        DispatchRequest req9 = new DispatchRequest("WO-9", "EQ-9",
                List.of(new DispatchRequest.Item("0088009", 1, "城东库", "保内",
                        List.of(SourceRef.fileCell("库存导出.xlsx", null, 9, "在库量", "1")))),
                "重启测试单");
        try (LocalStore store = LocalStore.open(db)) {
            PendingWritebackStore pending = new PendingWritebackStore(store);
            pending.put(new PendingWritebackStore.PendingEntry(
                    "k-restart", "WO-9", "0088009", "DRAFT-9-v1",
                    MAPPER.writeValueAsString(req9), 2, "对端停机", "t", "t"));
            key = "k-restart";
            assertEquals(1, pending.count());
        }
        // 模拟进程重启：重新打开同一库文件。
        try (LocalStore reopened = LocalStore.open(db)) {
            PendingWritebackStore pending = new PendingWritebackStore(reopened);
            PendingWritebackStore.PendingEntry entry = pending.find(key).orElseThrow();
            assertAll(
                    () -> assertEquals(1, pending.count(), "重启后队列仍在"),
                    () -> assertEquals("WO-9", entry.woNo()),
                    () -> assertEquals("0088009", entry.sku()),
                    () -> assertEquals("DRAFT-9-v1", entry.batchKey()),
                    () -> assertEquals(2, entry.attempts()),
                    () -> assertEquals("对端停机", entry.lastError()),
                    () -> assertTrue(entry.requestBody().contains("0088009"),
                            "原始请求体重启后完好"),
                    () -> assertTrue(entry.requestBody().contains("WO-9")));
        }
    }
}