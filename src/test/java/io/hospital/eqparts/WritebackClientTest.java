package io.hospital.eqparts;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import io.hospital.eqparts.adapters.HttpProblem;
import io.hospital.eqparts.agent.AgentLoop;
import io.hospital.eqparts.agent.AgentTools;
import io.hospital.eqparts.agent.ToolResult;
import io.hospital.eqparts.audit.IdempotencyStore;
import io.hospital.eqparts.audit.InMemoryThreadRepository;
import io.hospital.eqparts.audit.LocalStore;
import io.hospital.eqparts.audit.SqliteThreadRepository;
import io.hospital.eqparts.domain.AgentMode;
import io.hospital.eqparts.domain.ConfirmState;
import io.hospital.eqparts.domain.DemandRequest;
import io.hospital.eqparts.domain.DispatchDraft;
import io.hospital.eqparts.domain.SourceRef;
import io.hospital.eqparts.writeback.DispatchRequest;
import io.hospital.eqparts.writeback.DispatchRequestClient;
import io.hospital.eqparts.writeback.PendingNotifier;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.OutputStream;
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
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 写回与幂等验收（Task 11）：真实外发调用 + Idempotency-Key + 退避重试 +
 * pending_writeback + 确认闸门联接（闸门未过出站计数 0）。
 */
class WritebackClientTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    @TempDir
    Path tmp;

    private static DispatchRequest sampleRequest() {
        return new DispatchRequest("WO-EXAMPLE-001", "EQ-EXAMPLE-001",
                List.of(new DispatchRequest.Item("0088005", 1, "城东库·A区·1号架", "保内",
                        List.of(SourceRef.fileCell("parts-export-001.xlsx", "备件库存", 3,
                                "在库量", "2")))),
                "泵管漏水，急");
    }

    private static void respond(com.sun.net.httpserver.HttpExchange ex, int code, String body)
            throws java.io.IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        ex.getResponseHeaders().set("Content-Type", "application/json");
        ex.sendResponseHeaders(code, bytes.length);
        try (OutputStream os = ex.getResponseBody()) {
            os.write(bytes);
        }
    }

    @Test
    @DisplayName("正常外发：POST 带 Bearer + Idempotency-Key，回执号回写幂等键表与线程账")
    void submitSendsRealRequestAndRecordsReceipt() throws Exception {
        AtomicInteger posts = new AtomicInteger();
        AtomicReference<String> seenKey = new AtomicReference<>();
        AtomicReference<String> seenAuth = new AtomicReference<>();
        AtomicReference<String> seenBody = new AtomicReference<>();
        HttpServer itsm = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        itsm.createContext("/api/v1/work-orders/", ex -> {
            posts.incrementAndGet();
            seenKey.set(ex.getRequestHeaders().getFirst("Idempotency-Key"));
            seenAuth.set(ex.getRequestHeaders().getFirst("Authorization"));
            seenBody.set(new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            respond(ex, 201, """
                    {"receiptNo":"RCPT-WB-001","acceptedAt":"2026-12-20 12:00:00","state":"ACCEPTED"}
                    """);
        });
        itsm.start();
        try (LocalStore store = LocalStore.open(tmp.resolve("wb.sqlite"))) {
            IdempotencyStore keys = new IdempotencyStore(store);
            SqliteThreadRepository repo = new SqliteThreadRepository(store);
            List<String> events = new ArrayList<>();
            DispatchRequestClient client = new DispatchRequestClient(
                    new DispatchRequestClient.ClientConfig(
                            "http://127.0.0.1:" + itsm.getAddress().getPort() + "/",
                            "WB-TEST-TOKEN", 3000, 3),
                    keys, PendingNotifier.NOOP,
                    (type, payload) -> {
                        repo.appendEvent("TH-WB", type, payload);
                        events.add(type);
                    },
                    java.net.http.HttpClient.newHttpClient());

            DispatchRequestClient.SubmitResult result =
                    client.submit(sampleRequest(), "DRAFT-WB-v1", "张工");
            assertAll(
                    () -> assertTrue(result.ok()),
                    () -> assertEquals("RCPT-WB-001", result.receiptNo()),
                    () -> assertEquals("ACCEPTED", result.state()),
                    () -> assertEquals(1, result.externalCalls()),
                    () -> assertEquals(1, posts.get(), "对端只收到一张单"),
                    () -> assertEquals("Bearer WB-TEST-TOKEN", seenAuth.get()),
                    () -> assertTrue(seenKey.get().equals(result.idempotencyKey()),
                            "对端收到的 Idempotency-Key 与本地计算一致"),
                    () -> assertTrue(events.contains("WRITEBACK_CALL") && events.contains("RECEIPT"),
                            "外发调用元数据落线程账：" + events),
                    () -> assertFalse(seenBody.get().contains("WB-TEST-TOKEN"),
                            "请求体不含凭据"),
                    () -> assertTrue(seenBody.get().contains("0088005")
                            && seenBody.get().contains("WO-EXAMPLE-001")));

            // 幂等键表：回执已回写。
            IdempotencyStore.Entry entry = keys.find(result.idempotencyKey()).orElseThrow();
            assertAll(
                    () -> assertEquals("RCPT-WB-001", entry.receiptNo()),
                    () -> assertEquals("ACCEPTED", entry.state()),
                    () -> assertTrue(entry.completed()));
        } finally {
            itsm.stop(0);
        }
    }

    @Test
    @DisplayName("同键重投：返回同一回执号，且不再外发（对端仍只有一张单）")
    void replayWithSameKeyReturnsSameReceipt() throws Exception {
        AtomicInteger posts = new AtomicInteger();
        HttpServer itsm = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        itsm.createContext("/", ex -> {
            posts.incrementAndGet();
            respond(ex, 201, """
                    {"receiptNo":"RCPT-WB-002","acceptedAt":"2026-12-20 12:00:00","state":"ACCEPTED"}
                    """);
        });
        itsm.start();
        try (LocalStore store = LocalStore.open(tmp.resolve("wb-replay.sqlite"))) {
            IdempotencyStore keys = new IdempotencyStore(store);
            DispatchRequestClient client = new DispatchRequestClient(
                    new DispatchRequestClient.ClientConfig(
                            "http://127.0.0.1:" + itsm.getAddress().getPort(), "T", 3000, 3),
                    keys, PendingNotifier.NOOP, null, java.net.http.HttpClient.newHttpClient());

            DispatchRequestClient.SubmitResult first =
                    client.submit(sampleRequest(), "DRAFT-WB-v1", "张工");
            DispatchRequestClient.SubmitResult replay =
                    client.submit(sampleRequest(), "DRAFT-WB-v1", "张工");
            assertAll(
                    () -> assertTrue(first.ok()),
                    () -> assertTrue(replay.ok()),
                    () -> assertEquals(first.receiptNo(), replay.receiptNo(), "同键重投同一回执号"),
                    () -> assertTrue(replay.replayed()),
                    () -> assertEquals(0, replay.externalCalls(), "重投命中不再外发"),
                    () -> assertEquals(1, posts.get(), "对端只生成一张单"));

            // 批次键不同 = 不同的单（拆单重投语义，Task 38 细化）。
            DispatchRequestClient.SubmitResult other =
                    client.submit(sampleRequest(), "DRAFT-WB-v2", "张工");
            assertAll(
                    () -> assertTrue(other.ok()),
                    () -> assertEquals(2, posts.get()),
                    () -> assertFalse(other.idempotencyKey().equals(first.idempotencyKey())));
        } finally {
            itsm.stop(0);
        }
    }

    @Test
    @DisplayName("5xx 连续失败：退避重试 ≤3 次后置 pending_writeback + 托盘提示，不静默丢弃")
    void serverErrorGoesPendingAfterRetries() throws Exception {
        AtomicInteger posts = new AtomicInteger();
        HttpServer itsm = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        itsm.createContext("/", ex -> {
            posts.incrementAndGet();
            respond(ex, 503, "{\"error\":\"service unavailable\"}");
        });
        itsm.start();
        try (LocalStore store = LocalStore.open(tmp.resolve("wb-pending.sqlite"))) {
            IdempotencyStore keys = new IdempotencyStore(store);
            AtomicInteger notified = new AtomicInteger();
            AtomicReference<Integer> pendingCount = new AtomicReference<>();
            DispatchRequestClient client = new DispatchRequestClient(
                    new DispatchRequestClient.ClientConfig(
                            "http://127.0.0.1:" + itsm.getAddress().getPort(), "T", 3000, 3),
                    keys,
                    (count, error) -> {
                        notified.incrementAndGet();
                        pendingCount.set(count);
                    },
                    null, java.net.http.HttpClient.newHttpClient());

            DispatchRequestClient.SubmitResult result =
                    client.submit(sampleRequest(), "DRAFT-WB-v1", "张工");
            assertAll(
                    () -> assertFalse(result.ok()),
                    () -> assertTrue(result.pendingWriteback()),
                    () -> assertEquals(4, posts.get(), "首次 + 重试 3 次 = 4 次外发"),
                    () -> assertEquals(4, result.attempts()),
                    () -> assertEquals(1, notified.get(), "托盘提示发出"),
                    () -> assertTrue(pendingCount.get() >= 1),
                    () -> assertTrue(result.failureDetail().contains("503"), result.failureDetail()));

            // pending 队列：幂等键保持 PENDING，进程重启后仍在（Task 39 补发）。
            List<IdempotencyStore.Entry> pending = keys.pending();
            assertAll(
                    () -> assertEquals(1, pending.size()),
                    () -> assertEquals(result.idempotencyKey(), pending.get(0).key()),
                    () -> assertFalse(pending.get(0).completed()));
        } finally {
            itsm.stop(0);
        }
    }

    @Test
    @DisplayName("401 凭据无效：不重试直接 pending，错误全文无 token 明文")
    void unauthorizedGoesPendingWithoutRetry() throws Exception {
        AtomicInteger posts = new AtomicInteger();
        HttpServer itsm = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        itsm.createContext("/", ex -> {
            posts.incrementAndGet();
            respond(ex, 401, "{\"error\":\"invalid token\"}");
        });
        itsm.start();
        try (LocalStore store = LocalStore.open(tmp.resolve("wb-401.sqlite"))) {
            IdempotencyStore keys = new IdempotencyStore(store);
            List<String> events = new ArrayList<>();
            DispatchRequestClient client = new DispatchRequestClient(
                    new DispatchRequestClient.ClientConfig(
                            "http://127.0.0.1:" + itsm.getAddress().getPort(),
                            "SECRET-WB-TOKEN", 3000, 3),
                    keys, PendingNotifier.NOOP,
                    (type, payload) -> events.add(type + ":" + payload),
                    java.net.http.HttpClient.newHttpClient());

            DispatchRequestClient.SubmitResult result =
                    client.submit(sampleRequest(), "DRAFT-WB-v1", "张工");
            String everything = String.join("\n", events) + result.toString();
            assertAll(
                    () -> assertFalse(result.ok()),
                    () -> assertTrue(result.pendingWriteback()),
                    () -> assertEquals(1, posts.get(), "401 不可恢复，不重试"),
                    () -> assertTrue(result.failureDetail().contains("401")),
                    () -> assertFalse(everything.contains("SECRET-WB-TOKEN"),
                            "线程账与结果全文不得出现 token 明文"));
        } finally {
            itsm.stop(0);
        }
    }

    @Test
    @DisplayName("响应契约：缺 receiptNo / state 越界 → 协议错误进 pending，不静默接受")
    void responseContractViolationsGoPending() throws Exception {
        // 缺 receiptNo
        HttpServer s1 = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        s1.createContext("/", ex -> respond(ex, 200, "{\"acceptedAt\":\"2026-12-20\"}"));
        s1.start();
        // state 越界
        HttpServer s2 = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        s2.createContext("/", ex -> respond(ex, 200,
                "{\"receiptNo\":\"R1\",\"state\":\"MAYBE\"}"));
        s2.start();
        try (LocalStore store = LocalStore.open(tmp.resolve("wb-contract.sqlite"))) {
            IdempotencyStore keys = new IdempotencyStore(store);
            DispatchRequestClient c1 = new DispatchRequestClient(
                    new DispatchRequestClient.ClientConfig(
                            "http://127.0.0.1:" + s1.getAddress().getPort(), "T", 3000, 0),
                    keys, PendingNotifier.NOOP, null, java.net.http.HttpClient.newHttpClient());
            DispatchRequestClient c2 = new DispatchRequestClient(
                    new DispatchRequestClient.ClientConfig(
                            "http://127.0.0.1:" + s2.getAddress().getPort(), "T", 3000, 0),
                    keys, PendingNotifier.NOOP, null, java.net.http.HttpClient.newHttpClient());

            DispatchRequestClient.SubmitResult r1 = c1.submit(sampleRequest(), "B1", "张工");
            DispatchRequestClient.SubmitResult r2 = c2.submit(sampleRequest(), "B2", "张工");
            assertAll(
                    () -> assertTrue(r1.pendingWriteback()),
                    () -> assertTrue(r1.failureDetail().contains("receiptNo"), r1.failureDetail()),
                    () -> assertTrue(r2.pendingWriteback()),
                    () -> assertTrue(r2.failureDetail().contains("state 越界"), r2.failureDetail()),
                    () -> assertTrue(r2.failureDetail().contains("ACCEPTED"),
                            "要指出期望枚举：" + r2.failureDetail()));
        } finally {
            s1.stop(0);
            s2.stop(0);
        }
    }

    @Test
    @DisplayName("凭据位：fromEnvironment 读 $ITSM_API_BASE_URL / $ITSM_API_TOKEN，toString 掩码")
    void configReadsCredentialsFromEnvironment() throws Exception {
        Map<String, String> env = Map.of(
                "ITSM_API_BASE_URL", "http://itsm.hospital.local:8443/",
                "ITSM_API_TOKEN", "ENV-TOKEN-XYZ",
                "ITSM_MAX_RETRIES", "3");
        DispatchRequestClient.ClientConfig config =
                DispatchRequestClient.ClientConfig.fromEnvironment(env);
        assertAll(
                () -> assertEquals("http://itsm.hospital.local:8443/", config.itsmBaseUrl()),
                () -> assertEquals("ENV-TOKEN-XYZ", config.itsmApiToken()),
                () -> assertEquals(3, config.maxRetries()),
                () -> assertFalse(config.toString().contains("ENV-TOKEN-XYZ"),
                        "toString 不得出现明文：" + config));
        // 未配置 → 可读错误，不发请求。
        try (LocalStore cfgStore = openStore()) {
            DispatchRequestClient empty = new DispatchRequestClient(
                    new DispatchRequestClient.ClientConfig("", "", 1000, 0),
                    new IdempotencyStore(cfgStore), PendingNotifier.NOOP, null,
                    java.net.http.HttpClient.newHttpClient());
            HttpProblem p = assertThrows(HttpProblem.class,
                    () -> empty.submit(sampleRequest(), "B", "张工"));
            assertTrue(p.hint().contains("环境变量"), p.hint());
        }
    }

    private LocalStore openStore() {
        try {
            return LocalStore.open(tmp.resolve("cfg.sqlite"));
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
    }

    @Test
    @DisplayName("字段规范落盘：config/itsm-dispatch-spec.json 与请求体逐字段一致")
    void fieldSpecFileMatchesRequestShape() throws Exception {
        Path spec = Path.of("config/itsm-dispatch-spec.json");
        assertTrue(Files.exists(spec), "字段规范必须落盘：" + spec.toAbsolutePath());
        JsonNode node = MAPPER.readTree(Files.readString(spec, StandardCharsets.UTF_8));
        JsonNode body = node.get("requestBody");
        assertAll(
                () -> assertTrue(body.has("woNo") && body.get("woNo").get("required").asBoolean()),
                () -> assertTrue(body.has("assetNo")),
                () -> assertTrue(body.has("items")),
                () -> assertTrue(body.get("items").get("items").get("sku").has("required")),
                () -> assertTrue(body.get("items").get("items").get("evidenceRefs").has("required")),
                () -> assertEquals("POST", node.get("endpoint").get("method").asText()),
                () -> assertTrue(node.get("endpoint").get("headers").has("Idempotency-Key")));
        // 实际序列化产物含规范点名的全部字段。
        String json = DispatchRequestClient.serialize(sampleRequest());
        JsonNode actual = MAPPER.readTree(json);
        assertAll(
                () -> assertTrue(actual.has("woNo")),
                () -> assertTrue(actual.has("assetNo")),
                () -> assertTrue(actual.has("items")),
                () -> assertTrue(actual.get("items").get(0).has("sku")),
                () -> assertTrue(actual.get("items").get(0).has("qty")),
                () -> assertTrue(actual.get("items").get(0).has("location")),
                () -> assertTrue(actual.get("items").get(0).has("warrantyState")),
                () -> assertTrue(actual.get("items").get(0).has("evidenceRefs")),
                () -> assertTrue(actual.has("comment")));
    }

    @Test
    @DisplayName("确认闸门联接：闸门未过 → 写回客户端根本不被调用（出站计数 0）")
    void gateClosedMeansClientNeverCalled() throws Exception {
        AtomicInteger posts = new AtomicInteger();
        HttpServer itsm = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        itsm.createContext("/", ex -> {
            posts.incrementAndGet();
            respond(ex, 201, "{\"receiptNo\":\"RCPT-GATE\",\"state\":\"ACCEPTED\"}");
        });
        itsm.start();
        try (LocalStore store = LocalStore.open(tmp.resolve("wb-gate.sqlite"))) {
            IdempotencyStore keys = new IdempotencyStore(store);
            SqliteThreadRepository repo = new SqliteThreadRepository(store);
            DispatchRequestClient client = new DispatchRequestClient(
                    new DispatchRequestClient.ClientConfig(
                            "http://127.0.0.1:" + itsm.getAddress().getPort(), "T", 3000, 0),
                    keys, PendingNotifier.NOOP, null, java.net.http.HttpClient.newHttpClient());

            // AgentLoop 的写回工具接真实客户端。
            var catalog = AgentTools.standard(
                    args -> ToolResult.ok(Map.of("assetNo", "EQ-EXAMPLE-001", "model", "BS-200",
                            "suffix", "A", "serialNo", "SN-EXAMPLE-001",
                            "warrantyFrom", "2026-01-01", "warrantyTo", "2026-12-31",
                            "vendor", "示例医疗", "contractNo", "HT-1")),
                    args -> ToolResult.ok(Map.of("sku", args.get("sku"), "onHand", 2, "reserved", 1,
                            "inTransitEta", "", "location", "城东库·A区·1号架")),
                    args -> ToolResult.ok(Map.of()),
                    args -> ToolResult.ok(List.of()),
                    args -> {
                        // 真实写回：从草稿 JSON 还原调拨单递交。
                        String draftJson = (String) args.get("draftJson");
                        DispatchDraft draft;
                        try {
                            draft = MAPPER.readValue(draftJson, DispatchDraft.class);
                        } catch (java.io.IOException e) {
                            return ToolResult.failed("草稿反序列化失败：" + e.getMessage());
                        }
                        List<DispatchRequest.Item> items = draft.conclusions().stream()
                                .filter(c -> c.verdict() == io.hospital.eqparts.domain.Verdict.ACCEPT)
                                .map(c -> new DispatchRequest.Item(c.sku(), c.demandQty(),
                                        c.location(), c.warrantyState(), c.evidenceRefs()))
                                .toList();
                        DispatchRequestClient.SubmitResult r = client.submit(
                                new DispatchRequest(draft.woNo(), draft.assetNo(), items, "窗口递交"),
                                "DRAFT-GATE-v1", (String) args.get("operator"));
                        return r.ok()
                                ? ToolResult.ok(Map.of("receiptNo", r.receiptNo(),
                                        "acceptedAt", r.acceptedAt() == null ? "" : r.acceptedAt(),
                                        "state", r.state()))
                                : ToolResult.failed(r.failureDetail());
                    },
                    args -> ToolResult.ok(Map.of()));

            repo.createThread("TH-GATE", "WO-EXAMPLE-001", "EQ-EXAMPLE-001", AgentMode.PLAN);
            AgentLoop loop = new AgentLoop(catalog, repo);
            DemandRequest request = new DemandRequest("WO-EXAMPLE-001", "EQ-EXAMPLE-001",
                    "SN-EXAMPLE-001", "BS-200", "A", "2026-11-01",
                    List.of(new DemandRequest.DemandItem("0088005", 1)));
            loop.runTurn("TH-GATE", new io.hospital.eqparts.agent.TurnContext(request, "W1"));

            // 未确认 → 闸门关闭 → 客户端不被调用。
            io.hospital.eqparts.agent.SubmitOutcome blocked = loop.resume("TH-GATE", List.of(), "张工");
            assertAll(
                    () -> assertFalse(blocked.submitted()),
                    () -> assertEquals(0, blocked.externalCalls()),
                    () -> assertEquals(0, posts.get(), "闸门未过，ITSM 一次都没被调用"));

            // 切递交模式 + 全确认 → 真实外发一次拿回执。
            repo.setMode("TH-GATE", AgentMode.EDIT);
            io.hospital.eqparts.agent.SubmitOutcome done = loop.resume("TH-GATE",
                    List.of(new io.hospital.eqparts.binding.SubmitGateEvaluator.ItemConfirmation(
                            "0088005", ConfirmState.CONFIRMED, false, "张工", "2026-12-20 12:00")),
                    "张工");
            assertAll(
                    () -> assertTrue(done.submitted()),
                    () -> assertEquals("RCPT-GATE", done.receiptNo()),
                    () -> assertEquals(1, done.externalCalls()),
                    () -> assertEquals(1, posts.get()),
                    () -> assertEquals(io.hospital.eqparts.domain.ThreadStatus.COMPLETED,
                            repo.loadThread("TH-GATE").status()));
        } finally {
            itsm.stop(0);
        }
    }
}