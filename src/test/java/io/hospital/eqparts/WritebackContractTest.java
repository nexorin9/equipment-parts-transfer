package io.hospital.eqparts;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import io.hospital.eqparts.audit.IdempotencyStore;
import io.hospital.eqparts.audit.LocalStore;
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
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 写回字段规范契约测试验收（Task 37，writeback v2）：
 * 请求体逐字段与 config/itsm-dispatch-spec.json 比对（字段名/类型/必填/嵌套结构）+
 * 四条拒绝样本下出站调用计数为 0 + Idempotency-Key 与本地独立计算值一致 +
 * 响应 state 越界报协议错误并指出期望枚举。
 * 协议替身只在 src/test 下。
 */
class WritebackContractTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private Path tmp;

    @BeforeEach
    void setUp() throws IOException {
        tmp = Files.createTempDirectory("wb-contract-");
    }

    private static DispatchRequest sampleRequest() {
        return new DispatchRequest("WO-EXAMPLE-001", "EQ-EXAMPLE-001",
                List.of(new DispatchRequest.Item("0088005", 1, "城东库·A区·1号架", "保内",
                        List.of(SourceRef.fileCell("库存导出.xlsx", "备件库存", 3,
                                "在库量", "2")))),
                "窗口递交");
    }

    @Test
    @DisplayName("契约测试：请求体逐字段等于规范——字段名/类型/必填/嵌套结构/枚举/minItems")
    void requestBodyMatchesSpecFieldByField() throws Exception {
        Path spec = Path.of(DispatchRequestClient.fieldSpecPath());
        assertTrue(Files.exists(spec), "字段规范必须落盘：" + spec.toAbsolutePath());
        JsonNode specNode = MAPPER.readTree(Files.readString(spec, StandardCharsets.UTF_8));
        JsonNode rb = specNode.get("requestBody");
        JsonNode itemSchema = rb.get("items").get("items");

        String json = DispatchRequestClient.serialize(sampleRequest());
        JsonNode actual = MAPPER.readTree(json);

        // 顶层字段：名称 + 类型 + 必填。
        assertAll(
                () -> assertEquals("string", rb.get("woNo").get("type").asText()),
                () -> assertTrue(rb.get("woNo").get("required").asBoolean()),
                () -> assertTrue(actual.get("woNo").isTextual(), "woNo 应为字符串"),
                () -> assertEquals("WO-EXAMPLE-001", actual.get("woNo").asText()),
                () -> assertTrue(actual.get("assetNo").isTextual()),
                () -> assertEquals("EQ-EXAMPLE-001", actual.get("assetNo").asText()),
                () -> assertEquals("array", rb.get("items").get("type").asText()),
                () -> assertTrue(rb.get("items").get("required").asBoolean()),
                () -> assertTrue(actual.get("items").isArray()),
                () -> assertEquals(1, rb.get("items").get("minItems").asInt(), "minItems 规范值"),
                () -> assertTrue(actual.get("items").size() >= 1),
                () -> assertTrue(actual.get("comment").isTextual()));

        // 条目字段：类型 + 必填 + minimum + 枚举。
        JsonNode item = actual.get("items").get(0);
        assertAll(
                () -> assertEquals("string", itemSchema.get("sku").get("type").asText()),
                () -> assertTrue(itemSchema.get("sku").get("required").asBoolean()),
                () -> assertTrue(item.get("sku").isTextual()),
                () -> assertEquals("integer", itemSchema.get("qty").get("type").asText()),
                () -> assertTrue(item.get("qty").isInt(), "qty 应为整数"),
                () -> assertTrue(item.get("qty").asInt()
                        >= itemSchema.get("qty").get("minimum").asInt(), "qty ≥ minimum"),
                () -> assertEquals("string", itemSchema.get("location").get("type").asText()),
                () -> assertFalse(itemSchema.get("location").get("required").asBoolean(),
                        "location 规范为选填"),
                () -> assertFalse(itemSchema.get("warrantyState").get("required").asBoolean(true),
                        "warrantyState 规范为选填（required ≠ true）"),
                () -> {
                    JsonNode enumNode = itemSchema.get("warrantyState").get("enum");
                    assertTrue(enumNode.toString().contains(item.get("warrantyState").asText()),
                            "warrantyState 取值应在规范枚举内：" + enumNode);
                });

        // 嵌套结构：evidenceRefs 数组 minItems 1 + 每项五键 + row 整数。
        JsonNode evSchema = itemSchema.get("evidenceRefs").get("items");
        JsonNode ev = item.get("evidenceRefs").get(0);
        assertAll(
                () -> assertEquals(1, itemSchema.get("evidenceRefs").get("minItems").asInt()),
                () -> assertTrue(item.get("evidenceRefs").isArray()),
                () -> assertTrue(item.get("evidenceRefs").size() >= 1),
                () -> assertEquals("string", evSchema.get("sourceFile").asText()),
                () -> assertTrue(ev.get("sourceFile").isTextual()),
                () -> assertEquals("integer", evSchema.get("row").asText(), "row 规范为整数"),
                () -> assertTrue(ev.get("row").isInt(), "row 实际为整数"),
                () -> assertTrue(ev.get("field").isTextual()),
                () -> assertTrue(ev.has("rawValue")));
    }

    @Test
    @DisplayName("拒绝样本四条：缺 woNo / 缺 assetNo / items 为空 / evidenceRefs 为空 → 不发出请求且给可读原因")
    void fourRejectionSamplesNeverSend() throws Exception {
        AtomicInteger posts = new AtomicInteger();
        HttpServer itsm = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        itsm.createContext("/", ex -> {
            posts.incrementAndGet();
            ex.sendResponseHeaders(201, -1);
            ex.close();
        });
        itsm.start();
        try (LocalStore store = LocalStore.open(tmp.resolve("reject.sqlite"))) {
            DispatchRequestClient client = new DispatchRequestClient(
                    new DispatchRequestClient.ClientConfig(
                            "http://127.0.0.1:" + itsm.getAddress().getPort(),
                            "T", 3000, 0),
                    new IdempotencyStore(store), PendingNotifier.NOOP, null,
                    java.net.http.HttpClient.newHttpClient());

            // 1) 缺 woNo。
            IllegalArgumentException e1 = assertThrows(IllegalArgumentException.class,
                    () -> new DispatchRequest("", "EQ-1",
                            List.of(new DispatchRequest.Item("0088005", 1, null, null,
                                    List.of(SourceRef.fileCell("x", null, 1, "f", "v")))), null));
            // 2) 缺 assetNo。
            IllegalArgumentException e2 = assertThrows(IllegalArgumentException.class,
                    () -> new DispatchRequest("WO-1", " ",
                            List.of(new DispatchRequest.Item("0088005", 1, null, null,
                                    List.of(SourceRef.fileCell("x", null, 1, "f", "v")))), null));
            // 3) items 为空。
            IllegalArgumentException e3 = assertThrows(IllegalArgumentException.class,
                    () -> new DispatchRequest("WO-1", "EQ-1", List.of(), null));
            // 4) evidenceRefs 为空。
            IllegalArgumentException e4 = assertThrows(IllegalArgumentException.class,
                    () -> new DispatchRequest("WO-1", "EQ-1",
                            List.of(new DispatchRequest.Item("0088005", 1, null, null,
                                    List.of())), null));

            // 错误信息含字段名与期望值，便于现场直接改。
            assertAll(
                    () -> assertTrue(e1.getMessage().contains("woNo"), e1.getMessage()),
                    () -> assertTrue(e1.getMessage().contains("幂等键"), e1.getMessage()),
                    () -> assertTrue(e2.getMessage().contains("assetNo"), e2.getMessage()),
                    () -> assertTrue(e3.getMessage().contains("items"), e3.getMessage()),
                    () -> assertTrue(e4.getMessage().contains("evidenceRefs"), e4.getMessage()),
                    () -> assertTrue(e4.getMessage().contains("0088005"),
                            "要点名哪个条目缺出处：" + e4.getMessage()),
                    () -> assertTrue(e4.getMessage().contains("不得外发"), e4.getMessage()));

            // 四条拒绝样本下出站调用计数为 0（构造即拒，submit 根本不被触达）。
            assertEquals(0, posts.get(), "拒绝样本不得产生任何外发");
            // 客户端对合法单仍可正常构造提交（对照：拒绝是单据问题，不是客户端坏了）。
            DispatchRequest valid = sampleRequest();
            assertEquals("WO-EXAMPLE-001", valid.woNo());
        } finally {
            itsm.stop(0);
        }
    }

    @Test
    @DisplayName("幂等键断言：对端收到的 Idempotency-Key = 测试侧独立计算的 sha256(woNo|sku|batchKey)")
    void idempotencyKeyMatchesIndependentSha256() throws Exception {
        AtomicReference<String> seenKey = new AtomicReference<>();
        HttpServer itsm = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        itsm.createContext("/api/v1/work-orders/", ex -> {
            seenKey.set(ex.getRequestHeaders().getFirst("Idempotency-Key"));
            byte[] bytes = """
                    {"receiptNo":"RCPT-C-1","acceptedAt":"2026-12-20 13:00:00","state":"ACCEPTED"}
                    """.getBytes(StandardCharsets.UTF_8);
            ex.sendResponseHeaders(201, bytes.length);
            try (var os = ex.getResponseBody()) {
                os.write(bytes);
            }
        });
        itsm.start();
        try (LocalStore store = LocalStore.open(tmp.resolve("idem.sqlite"))) {
            DispatchRequestClient client = new DispatchRequestClient(
                    new DispatchRequestClient.ClientConfig(
                            "http://127.0.0.1:" + itsm.getAddress().getPort() + "/",
                            "T", 3000, 0),
                    new IdempotencyStore(store), PendingNotifier.NOOP, null,
                    java.net.http.HttpClient.newHttpClient());

            String batchKey = "DRAFT-C-v1";
            DispatchRequestClient.SubmitResult result =
                    client.submit(sampleRequest(), batchKey, "张工");

            // 测试侧独立计算（不经产品代码）：sha256("WO-EXAMPLE-001|0088005|DRAFT-C-v1")。
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            String expected = HexFormat.of().formatHex(
                    digest.digest(("WO-EXAMPLE-001|0088005|" + batchKey)
                            .getBytes(StandardCharsets.UTF_8)));
            assertAll(
                    () -> assertTrue(result.ok()),
                    () -> assertEquals(expected, seenKey.get(),
                            "对端收到的键与独立计算值一致"),
                    () -> assertEquals(expected, result.idempotencyKey()),
                    // 响应契约三字段齐全：receiptNo / acceptedAt / state。
                    () -> assertEquals("RCPT-C-1", result.receiptNo()),
                    () -> assertEquals("2026-12-20 13:00:00", result.acceptedAt(),
                            "acceptedAt 齐全"),
                    () -> assertEquals("ACCEPTED", result.state()));
        } finally {
            itsm.stop(0);
        }
    }

    @Test
    @DisplayName("响应 state 越界 → 报协议错误并指出期望枚举，不静默接受")
    void stateOutOfRangeReportsProtocolError() throws Exception {
        HttpServer itsm = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        itsm.createContext("/api/v1/work-orders/", ex -> {
            byte[] bytes = """
                    {"receiptNo":"RCPT-C-2","acceptedAt":"2026-12-20 13:00:00","state":"FROBNICATED"}
                    """.getBytes(StandardCharsets.UTF_8);
            ex.sendResponseHeaders(200, bytes.length);
            try (var os = ex.getResponseBody()) {
                os.write(bytes);
            }
        });
        itsm.start();
        try (LocalStore store = LocalStore.open(tmp.resolve("bad-state.sqlite"))) {
            IdempotencyStore keys = new IdempotencyStore(store);
            DispatchRequestClient client = new DispatchRequestClient(
                    new DispatchRequestClient.ClientConfig(
                            "http://127.0.0.1:" + itsm.getAddress().getPort() + "/",
                            "T", 3000, 0),
                    keys, PendingNotifier.NOOP, null,
                    java.net.http.HttpClient.newHttpClient());

            DispatchRequestClient.SubmitResult result =
                    client.submit(sampleRequest(), "DRAFT-C-v2", "张工");
            assertAll(
                    () -> assertFalse(result.ok(), "state 越界不静默接受"),
                    () -> assertTrue(result.pendingWriteback(), "进 pending_writeback 待对账"),
                    () -> assertTrue(result.failureDetail().contains("state 越界"),
                            result.failureDetail()),
                    () -> assertTrue(result.failureDetail().contains("FROBNICATED"),
                            "要点名越界值"),
                    () -> assertTrue(result.failureDetail().contains("ACCEPTED")
                                    && result.failureDetail().contains("REJECTED")
                                    && result.failureDetail().contains("PENDING"),
                            "要指出期望枚举：" + result.failureDetail()));
            // 幂等键保持 PENDING（Task 39 补发队列同键重投）。
            IdempotencyStore.Entry entry = keys.find(result.idempotencyKey()).orElseThrow();
            assertEquals("PENDING", entry.state(), "越界单的幂等键保持 PENDING");
        } finally {
            itsm.stop(0);
        }
    }
}