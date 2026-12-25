package io.hospital.eqparts;

import com.sun.net.httpserver.HttpServer;
import io.hospital.eqparts.agent.AgentTools;
import io.hospital.eqparts.agent.ContextProjector;
import io.hospital.eqparts.agent.EventRecord;
import io.hospital.eqparts.agent.ToolResult;
import io.hospital.eqparts.audit.BackupManager;
import io.hospital.eqparts.audit.EventTrimming;
import io.hospital.eqparts.audit.IdempotencyStore;
import io.hospital.eqparts.audit.LocalStore;
import io.hospital.eqparts.audit.SqliteThreadRepository;
import io.hospital.eqparts.domain.AgentMode;
import io.hospital.eqparts.domain.SourceRef;
import io.hospital.eqparts.writeback.DispatchRequest;
import io.hospital.eqparts.writeback.DispatchRequestClient;
import io.hospital.eqparts.writeback.PendingNotifier;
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

import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 事件裁剪 + 上下文投影治理 + 备份导出恢复演练验收（Task 40，audit v3）：
 * 裁剪后仍可回放最近轮次且裁剪记录落盘 / 审计链裁剪后仍通过 /
 * 备份文件带 schema 版本 / 恢复后同幂等键重投返回同一回执号 /
 * reports 与 tests/gold 未被裁剪或备份任务改动。
 */
class AuditEvolutionTest {

    private Path tmp;

    @BeforeEach
    void setUp() throws IOException {
        tmp = Files.createTempDirectory("audit-evolution-");
    }

    /** 目录快照：文件数 + 每个文件的 mtime（裁剪与备份不得触碰证据目录）。 */
    private static Map<Path, Long> snapshotDir(Path dir) throws IOException {
        Map<Path, Long> snap = new java.util.TreeMap<>();
        if (!Files.exists(dir)) {
            return snap;
        }
        try (var stream = Files.walk(dir)) {
            stream.filter(Files::isRegularFile).forEach(p -> {
                try {
                    snap.put(p, Files.getLastModifiedTime(p).toMillis());
                } catch (IOException e) {
                    throw new RuntimeException(e);
                }
            });
        }
        return snap;
    }

    private static DispatchRequest sampleRequest() {
        return new DispatchRequest("WO-BK-001", "EQ-BK-001",
                List.of(new DispatchRequest.Item("0088005", 1, "城东库", "保内",
                        List.of(SourceRef.fileCell("库存导出.xlsx", null, 3, "在库量", "2")))),
                "备份演练单");
    }

    @Test
    @DisplayName("事件裁剪：保留最近 2 轮 + 终态带回执；裁剪记录落盘；审计链裁剪后仍通过")
    void trimmingKeepsRecentTurnsAndReceipts() throws Exception {
        Map<Path, Long> goldBefore = snapshotDir(Path.of("tests/gold"));
        Map<Path, Long> reportsBefore = snapshotDir(Path.of("reports"));

        try (LocalStore store = LocalStore.open(tmp.resolve("trim.sqlite"))) {
            SqliteThreadRepository repo = new SqliteThreadRepository(store);
            repo.createThread("TH-TRIM", "WO-1", "EQ-1", AgentMode.PLAN);
            // 6 轮问答事件。
            for (int t = 1; t <= 6; t++) {
                repo.appendEvent("TH-TRIM", "TURN_STARTED", "第 " + t + " 轮");
                repo.appendEvent("TH-TRIM", "QUESTION_ASKED", "第 " + t + " 轮问题内容");
                repo.appendEvent("TH-TRIM", "TOOL_CALL", "read_parts sku=008800" + t);
            }
            // 终态带回执（受保护，永不裁）。
            repo.appendEvent("TH-TRIM", "RECEIPT", "回执号 RCPT-TRIM");
            repo.appendEvent("TH-TRIM", "COMPLETED", "工单进入库管审");

            int before = repo.events("TH-TRIM").size();
            EventTrimming.TrimReport report = EventTrimming.trim(repo, "TH-TRIM", 2);
            List<EventRecord> after = repo.events("TH-TRIM");

            assertAll(
                    () -> assertTrue(report.trimmedEvents() > 0, "应有裁剪"),
                    () -> assertEquals(before - report.trimmedEvents() + 1, after.size(),
                            "裁多少 + 裁剪记录本身"),
                    // 裁剪记录可查。
                    () -> assertTrue(after.stream().anyMatch(e ->
                                    e.type().equals("THREAD_TRIMMED")
                                            && e.payload().contains("裁剪")),
                            "THREAD_TRIMMED 留痕"),
                    // 最近轮次仍可回放。
                    () -> assertTrue(after.stream().anyMatch(e -> e.payload().contains("第 6 轮")),
                            "最近一轮在"),
                    () -> assertTrue(after.stream().anyMatch(e -> e.payload().contains("第 5 轮")),
                            "保留窗口内两轮都在"),
                    () -> assertFalse(after.stream().anyMatch(e -> e.payload().equals("第 1 轮")),
                            "窗口外旧轮已裁"),
                    // 终态带回执保留。
                    () -> assertTrue(after.stream().anyMatch(e ->
                            e.type().equals("RECEIPT") && e.payload().contains("RCPT-TRIM"))),
                    () -> assertTrue(after.stream().anyMatch(e -> e.type().equals("COMPLETED"))),
                    () -> assertTrue(after.stream().anyMatch(e ->
                            e.type().equals("THREAD_CREATED")), "线程身份保留"),
                    // 审计链裁剪后仍通过（重建链 + 裁剪记录挂链）。
                    () -> assertTrue(store.verifyAuditChain("TH-TRIM").isEmpty(),
                            store.verifyAuditChain("TH-TRIM").toString()));

            // 投影治理（与 Task 25 联动）：裁剪后的账投影仍只取最近 N 轮 + token 不超上限。
            var catalog = AgentTools.standard(
                    args -> ToolResult.ok(Map.of("assetNo", "EQ-1", "model", "BS-200",
                            "suffix", "A", "serialNo", "SN-1", "warrantyFrom", "2026-01-01",
                            "warrantyTo", "2026-12-31", "vendor", "示例医疗", "contractNo", "HT-1")),
                    args -> ToolResult.ok(Map.of("sku", args.get("sku"), "onHand", 2,
                            "reserved", 1, "inTransitEta", "", "location", "城东库")),
                    args -> ToolResult.ok(Map.of()),
                    args -> ToolResult.ok(List.of()),
                    args -> ToolResult.ok(Map.of("receiptNo", "R")),
                    args -> ToolResult.ok(Map.of()));
            ContextProjector.Projection projection = ContextProjector.project(
                    "TH-TRIM", repo, catalog, "你是备件调拨协办", 2, 5000);
            assertAll(
                    () -> assertTrue(projection.keptTurns() <= 2,
                            "投影只取最近轮：" + projection.keptTurns()),
                    () -> assertTrue(projection.estimatedTokens() <= 5000,
                            "token 估算不超上限：" + projection.estimatedTokens()),
                    () -> assertFalse(projection.messages().isEmpty()));
        }

        // 裁剪与备份不触碰 tests/gold 与 reports 下的证据文件。
        assertEquals(goldBefore, snapshotDir(Path.of("tests/gold")), "tests/gold 不得被改动");
        assertEquals(reportsBefore, snapshotDir(Path.of("reports")), "reports 不得被改动");
    }

    @Test
    @DisplayName("备份导出：整库 JSON 备份带 schema 版本号，各表条数可核")
    void backupCarriesSchemaVersion() throws Exception {
        try (LocalStore store = LocalStore.open(tmp.resolve("backup-src.sqlite"))) {
            SqliteThreadRepository repo = new SqliteThreadRepository(store);
            repo.createThread("TH-BK", "WO-BK-001", "EQ-BK-001", AgentMode.PLAN);
            repo.appendEvent("TH-BK", "TURN_STARTED", "第 1 轮");
            repo.appendEvent("TH-BK", "RECEIPT", "回执号 RCPT-BK");
            IdempotencyStore keys = new IdempotencyStore(store);
            keys.putIfAbsent("k-bk-1", "WO-BK-001", "0088005", "DRAFT-BK-v1");
            keys.complete("k-bk-1", "RCPT-BK", "ACCEPTED");

            Path backup = tmp.resolve("eqparts-backup.json");
            BackupManager.Manifest manifest = BackupManager.export(store, backup);
            assertAll(
                    () -> assertTrue(Files.exists(backup), "备份文件落盘"),
                    () -> assertEquals(LocalStore.SCHEMA_VERSION, manifest.schemaVersion(),
                            "备份带 schema 版本号"),
                    () -> assertEquals("eqparts-backup/v1",
                            readSpec(backup), "备份 spec 标识"),
                    () -> assertTrue(manifest.tableCounts().get("threads") >= 1),
                    () -> assertTrue(manifest.tableCounts().get("events") >= 2),
                    () -> assertTrue(manifest.tableCounts().get("idempotency_keys") >= 1),
                    () -> assertTrue(manifest.bytes() > 0));
        }
    }

    private static String readSpec(Path backup) throws IOException {
        var node = new com.fasterxml.jackson.databind.ObjectMapper()
                .readTree(Files.readString(backup, StandardCharsets.UTF_8));
        return node.get("spec").asText();
    }

    @Test
    @DisplayName("恢复演练：恢复出完整线程与幂等键表；同幂等键重投返回同一回执号（不二次外发）")
    void restoreThenReplayReturnsSameReceipt() throws Exception {
        AtomicInteger posts = new AtomicInteger();
        HttpServer itsm = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        itsm.createContext("/api/v1/work-orders/", ex -> {
            posts.incrementAndGet();
            byte[] bytes = """
                    {"receiptNo":"RCPT-BK-1","acceptedAt":"2026-12-20 16:00:00","state":"ACCEPTED"}
                    """.getBytes(StandardCharsets.UTF_8);
            ex.sendResponseHeaders(201, bytes.length);
            try (var os = ex.getResponseBody()) {
                os.write(bytes);
            }
        });
        itsm.start();
        try {
            // 1) 建线程 + 正常递交拿回执。
            try (LocalStore store = LocalStore.open(tmp.resolve("restore-src.sqlite"))) {
                SqliteThreadRepository repo = new SqliteThreadRepository(store);
                repo.createThread("TH-BK-001", "WO-BK-001", "EQ-BK-001", AgentMode.PLAN);
                repo.appendEvent("TH-BK-001", "TURN_STARTED", "第 1 轮");
                IdempotencyStore keys = new IdempotencyStore(store);
                DispatchRequestClient client = new DispatchRequestClient(
                        new DispatchRequestClient.ClientConfig(
                                "http://127.0.0.1:" + itsm.getAddress().getPort() + "/",
                                "T", 3000, 0),
                        keys, PendingNotifier.NOOP, null,
                        java.net.http.HttpClient.newHttpClient());
                DispatchRequestClient.SubmitResult r1 =
                        client.submit(sampleRequest(), "DRAFT-BK-v1", "张工");
                assertTrue(r1.ok());
                String key = r1.idempotencyKey();

                // 2) 备份导出。
                Path backup = tmp.resolve("restore-backup.json");
                BackupManager.export(store, backup);

                // 3) 恢复演练：新库恢复——完整线程与幂等键表。
                try (LocalStore restored = LocalStore.open(tmp.resolve("restore-dst.sqlite"))) {
                    BackupManager.Manifest rm = BackupManager.restore(backup, restored);
                    IdempotencyStore keys2 = new IdempotencyStore(restored);
                    SqliteThreadRepository repo2 = new SqliteThreadRepository(restored);

                    assertAll(
                            () -> assertTrue(rm.tableCounts().get("idempotency_keys") >= 1),
                            () -> assertTrue(rm.tableCounts().get("threads") >= 1,
                                    "线程表恢复"),
                            () -> assertNotNull(repo2.loadThread("TH-BK-001"),
                                    "线程账完整恢复"),
                            () -> assertEquals("WO-BK-001",
                                    repo2.loadThread("TH-BK-001").woNo()),
                            () -> assertTrue(keys2.find(key).isPresent(), "幂等键恢复"),
                            () -> assertEquals("RCPT-BK-1",
                                    keys2.find(key).orElseThrow().receiptNo(),
                                    "回执号恢复"),
                            () -> assertTrue(keys2.find(key).orElseThrow().completed()),
                            () -> assertEquals(repo.events("TH-BK-001").size(),
                                    repo2.events("TH-BK-001").size(),
                                    "事件账条数一致"));

                    // 4) 同幂等键重投 → 命中同一回执号，不二次外发。
                    DispatchRequestClient client2 = new DispatchRequestClient(
                            new DispatchRequestClient.ClientConfig(
                                    "http://127.0.0.1:" + itsm.getAddress().getPort() + "/",
                                    "T", 3000, 0),
                            keys2, PendingNotifier.NOOP, null,
                            java.net.http.HttpClient.newHttpClient());
                    DispatchRequestClient.SubmitResult r2 =
                            client2.submit(sampleRequest(), "DRAFT-BK-v1", "张工");
                    assertAll(
                            () -> assertTrue(r2.replayed(), "同键重投命中（未外发）"),
                            () -> assertEquals("RCPT-BK-1", r2.receiptNo(),
                                    "取回同一回执号"),
                            () -> assertEquals(0, r2.externalCalls()),
                            () -> assertEquals(1, posts.get(),
                                    "对端始终只收到一张单（恢复后重投未新增外发）"));
                }
            }
        } finally {
            itsm.stop(0);
        }
    }
}