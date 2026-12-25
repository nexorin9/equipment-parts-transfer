package io.hospital.eqparts;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import io.hospital.eqparts.audit.IdempotencyStore;
import io.hospital.eqparts.audit.LocalStore;
import io.hospital.eqparts.domain.SourceRef;
import io.hospital.eqparts.writeback.DispatchRequest;
import io.hospital.eqparts.writeback.DispatchRequestClient;
import io.hospital.eqparts.writeback.IdempotencyKey;
import io.hospital.eqparts.writeback.PartialSubmitCoordinator.ItemReceipt;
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
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 部分成功与逐条回执验收（Task 38，writeback v3）：三类边界用例——
 * 全部成功 / 部分成功 / 全部失败——成功条目只递交一次、失败条目可单独重试
 * 并沿用原幂等键（同键命中同一回执号）、逐条回执与草稿条目一一对应且落盘。
 * 协议替身只在 src/test 下。
 */
class PartialSubmitTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private Path tmp;

    @BeforeEach
    void setUp() throws IOException {
        tmp = Files.createTempDirectory("partial-");
    }

    private static DispatchRequest threeItemRequest() {
        return new DispatchRequest("WO-P-001", "EQ-P-001",
                List.of(
                        new DispatchRequest.Item("0088005", 1, "城东库", "保内",
                                List.of(SourceRef.fileCell("库存导出.xlsx", null, 3, "在库量", "2"))),
                        new DispatchRequest.Item("0088006", 2, "城东库", "保内",
                                List.of(SourceRef.fileCell("库存导出.xlsx", null, 4, "在库量", "1"))),
                        new DispatchRequest.Item("0088007", 1, "城南库", "保外",
                                List.of(SourceRef.fileCell("库存导出.xlsx", null, 5, "在库量", "0")))),
                "三件调拨");
    }

    /** 替身：按 sku 记递交次数；响应体固定（含或不含逐条 items）。 */
    private HttpServer startStub(String responseBody, Map<String, AtomicInteger> postsBySku)
            throws IOException {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/api/v1/work-orders/", ex -> {
            String body = new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            com.fasterxml.jackson.databind.JsonNode node = MAPPER.readTree(body);
            for (var item : node.get("items")) {
                String sku = item.get("sku").asText();
                postsBySku.computeIfAbsent(sku, k -> new AtomicInteger()).incrementAndGet();
            }
            byte[] bytes = responseBody.getBytes(StandardCharsets.UTF_8);
            ex.sendResponseHeaders(201, bytes.length);
            try (var os = ex.getResponseBody()) {
                os.write(bytes);
            }
        });
        server.start();
        return server;
    }

    private DispatchRequestClient client(HttpServer server, List<String> receiptEvents) {
        return new DispatchRequestClient(
                new DispatchRequestClient.ClientConfig(
                        "http://127.0.0.1:" + server.getAddress().getPort() + "/",
                        "T", 3000, 0),
                null, PendingNotifier.NOOP,
                (type, payload) -> {
                    if ("ITEM_RECEIPT".equals(type)) {
                        receiptEvents.add(payload);
                    }
                },
                java.net.http.HttpClient.newHttpClient());
    }

    @Test
    @DisplayName("边界 1/3 全部成功：无待重试部分，逐条回执全受理且与草稿条目一一对应落盘")
    void allAccepted() throws Exception {
        Map<String, AtomicInteger> posts = new ConcurrentHashMap<>();
        String response = """
                {"receiptNo":"RCPT-P-ALL","acceptedAt":"2026-12-20 14:00:00","state":"ACCEPTED",
                 "items":[{"sku":"0088005","state":"ACCEPTED"},
                          {"sku":"0088006","state":"ACCEPTED"},
                          {"sku":"0088007","state":"ACCEPTED"}]}
                """;
        HttpServer server = startStub(response, posts);
        List<String> events = new ArrayList<>();
        try (LocalStore store = LocalStore.open(tmp.resolve("all.sqlite"))) {
            DispatchRequestClient client = new DispatchRequestClient(
                    new DispatchRequestClient.ClientConfig(
                            "http://127.0.0.1:" + server.getAddress().getPort() + "/",
                            "T", 3000, 0),
                    new IdempotencyStore(store), PendingNotifier.NOOP,
                    (type, payload) -> {
                        if ("ITEM_RECEIPT".equals(type)) {
                            events.add(payload);
                        }
                    },
                    java.net.http.HttpClient.newHttpClient());
            DispatchRequestClient.SplitSubmitResult result =
                    client.submitWithSplit(threeItemRequest(), "DRAFT-P-v1", "张工");
            assertAll(
                    () -> assertTrue(result.base().ok()),
                    () -> assertEquals("RCPT-P-ALL", result.base().receiptNo()),
                    () -> assertNull(result.retryPart(), "全部成功 → 无待重试部分"),
                    () -> assertEquals(3, result.itemReceipts().size(), "逐条回执与草稿条目一一对应"),
                    () -> assertTrue(result.itemReceipts().stream().allMatch(ItemReceipt::accepted)),
                    () -> assertTrue(result.itemReceipts().stream()
                            .allMatch(r -> "RCPT-P-ALL".equals(r.receiptNo())
                                    && "2026-12-20 14:00:00".equals(r.acceptedAt()))),
                    () -> assertEquals(3, events.size(), "逐条回执落盘（ITEM_RECEIPT 事件）"),
                    () -> assertTrue(events.stream().anyMatch(e -> e.contains("0088005")
                            && e.contains("已受理") && e.contains("RCPT-P-ALL"))),
                    () -> assertEquals(1, posts.get("0088005").get(), "每件只递交一次"),
                    () -> assertEquals(1, posts.get("0088006").get()),
                    () -> assertEquals(1, posts.get("0088007").get()));
        } finally {
            server.stop(0);
        }
    }

    @Test
    @DisplayName("边界 2/3 部分成功：成功条目只递交一次；失败条目拆出可单独重试并沿用原幂等键")
    void partialSuccessSplitsAndRetries() throws Exception {
        Map<String, AtomicInteger> posts = new ConcurrentHashMap<>();
        String response = """
                {"receiptNo":"RCPT-P-PART","acceptedAt":"2026-12-20 14:10:00","state":"ACCEPTED",
                 "items":[{"sku":"0088005","state":"ACCEPTED"},
                          {"sku":"0088006","state":"REJECTED","reason":"该件无货"},
                          {"sku":"0088007","state":"ACCEPTED"}]}
                """;
        HttpServer server = startStub(response, posts);
        List<String> events = new ArrayList<>();
        try (LocalStore store = LocalStore.open(tmp.resolve("partial.sqlite"))) {
            DispatchRequestClient client = new DispatchRequestClient(
                    new DispatchRequestClient.ClientConfig(
                            "http://127.0.0.1:" + server.getAddress().getPort() + "/",
                            "T", 3000, 0),
                    new IdempotencyStore(store), PendingNotifier.NOOP,
                    (type, payload) -> {
                        if ("ITEM_RECEIPT".equals(type)) {
                            events.add(payload);
                        }
                    },
                    java.net.http.HttpClient.newHttpClient());

            // 第一次递交：部分成功。
            DispatchRequestClient.SplitSubmitResult first =
                    client.submitWithSplit(threeItemRequest(), "DRAFT-P-v2", "张工");
            assertAll(
                    () -> assertTrue(first.base().ok()),
                    () -> assertNotNull(first.retryPart(), "失败条目拆出待重试的一张"),
                    () -> assertEquals(1, first.retryPart().items().size()),
                    () -> assertEquals("0088006", first.retryPart().items().get(0).sku()),
                    () -> assertEquals(2, first.retryPart().items().get(0).qty(),
                            "拆单保留原条目数量"),
                    () -> assertEquals(3, first.itemReceipts().size()),
                    () -> {
                        ItemReceipt rejected = first.itemReceipts().stream()
                                .filter(r -> r.sku().equals("0088006")).findFirst().orElseThrow();
                        assertFalse(rejected.accepted());
                        assertEquals("该件无货", rejected.failureReason(), "失败条目保留原因");
                        assertNull(rejected.receiptNo(), "失败条目无回执号");
                    },
                    () -> assertTrue(events.stream()
                            .anyMatch(e -> e.contains("0088006") && e.contains("被拒")
                                    && e.contains("该件无货")), "被拒条目回执落盘"),
                    () -> assertEquals(1, posts.get("0088005").get(), "成功条目只递交一次"),
                    () -> assertEquals(1, posts.get("0088007").get(), "成功条目只递交一次"));

            // 单独重试失败条目：幂等键 = sha256(woNo|失败件号|batchKey)（沿用原批次键）。
            String retryKey = IdempotencyKey.generateForDispatch(
                    "WO-P-001", List.of("0088006"), "DRAFT-P-v2");
            DispatchRequestClient.SplitSubmitResult retry1 =
                    client.submitWithSplit(first.retryPart(), "DRAFT-P-v2", "张工");
            assertTrue(retry1.base().ok());
            assertEquals(retryKey, retry1.base().idempotencyKey(), "重试用该条目集的幂等键");

            // 重试再投一次：同键命中 → 同一回执号，不生成第二张单（外发计数不变）。
            int posts0088006Before = posts.get("0088006").get();
            DispatchRequestClient.SubmitResult replay =
                    client.submit(first.retryPart(), "DRAFT-P-v2", "张工");
            assertAll(
                    () -> assertTrue(replay.replayed(), "同键重投命中（不二次外发）"),
                    () -> assertEquals(retryKey, replay.idempotencyKey(),
                            "重试沿用原幂等键"),
                    () -> assertEquals(posts0088006Before, posts.get("0088006").get(),
                            "重投未产生新的外发"),
                    () -> assertEquals(retry1.base().receiptNo(), replay.receiptNo(),
                            "同键取回同一回执号"));
            // 成功条目始终只递交一次（重试不牵连）。
            assertEquals(1, posts.get("0088005").get());
            assertEquals(1, posts.get("0088007").get());
        } finally {
            server.stop(0);
        }
    }

    @Test
    @DisplayName("边界 3/3 全部失败：整单进待重试，逐条回执带原因；不阻断工单其它流程")
    void allFailedKeepsRetryAndDoesNotBlock() throws Exception {
        Map<String, AtomicInteger> posts = new ConcurrentHashMap<>();
        String response = """
                {"receiptNo":"RCPT-P-NO","acceptedAt":"2026-12-20 14:20:00","state":"REJECTED",
                 "items":[{"sku":"0088005","state":"REJECTED","reason":"已被其它工单占用"},
                          {"sku":"0088006","state":"REJECTED","reason":"该件无货"},
                          {"sku":"0088007","state":"REJECTED","reason":"库位盘点中"}]}
                """;
        HttpServer server = startStub(response, posts);
        List<String> events = new ArrayList<>();
        try (LocalStore store = LocalStore.open(tmp.resolve("allfail.sqlite"))) {
            DispatchRequestClient client = new DispatchRequestClient(
                    new DispatchRequestClient.ClientConfig(
                            "http://127.0.0.1:" + server.getAddress().getPort() + "/",
                            "T", 3000, 0),
                    new IdempotencyStore(store), PendingNotifier.NOOP,
                    (type, payload) -> {
                        if ("ITEM_RECEIPT".equals(type)) {
                            events.add(payload);
                        }
                    },
                    java.net.http.HttpClient.newHttpClient());
            DispatchRequestClient.SplitSubmitResult result =
                    client.submitWithSplit(threeItemRequest(), "DRAFT-P-v3", "张工");
            assertAll(
                    () -> assertNotNull(result.retryPart(), "全部失败 → 整单进待重试"),
                    () -> assertEquals(3, result.retryPart().items().size()),
                    () -> assertEquals(3, result.itemReceipts().size(),
                            "逐条回执与草稿条目一一对应"),
                    () -> assertTrue(result.itemReceipts().stream()
                            .noneMatch(ItemReceipt::accepted)),
                    () -> assertTrue(result.itemReceipts().stream()
                            .allMatch(r -> r.failureReason() != null && !r.failureReason().isBlank()),
                            "失败条目各带原因"),
                    () -> assertEquals(3, events.size(), "三条被拒回执落盘"),
                    () -> assertTrue(events.stream().anyMatch(e -> e.contains("已被其它工单占用"))));

            // 不阻断工单其它流程：另一张单照常递交。
            DispatchRequest other = new DispatchRequest("WO-P-002", "EQ-P-002",
                    List.of(new DispatchRequest.Item("0099001", 1, "城西库", "保内",
                            List.of(SourceRef.fileCell("库存导出.xlsx", null, 9, "在库量", "3")))),
                    "另一台机器");
            HttpServer server2 = startStub("""
                    {"receiptNo":"RCPT-P-OTHER","acceptedAt":"2026-12-20 14:25:00","state":"ACCEPTED",
                     "items":[{"sku":"0099001","state":"ACCEPTED"}]}
                    """, posts);
            try {
                DispatchRequestClient client2 = new DispatchRequestClient(
                        new DispatchRequestClient.ClientConfig(
                                "http://127.0.0.1:" + server2.getAddress().getPort() + "/",
                                "T", 3000, 0),
                        new IdempotencyStore(store), PendingNotifier.NOOP, null,
                        java.net.http.HttpClient.newHttpClient());
                DispatchRequestClient.SubmitResult otherResult =
                        client2.submit(other, "DRAFT-P2-v1", "李工");
                assertAll(
                        () -> assertTrue(otherResult.ok(), "失败条目不阻断其它单递交"),
                        () -> assertEquals("RCPT-P-OTHER", otherResult.receiptNo()));
            } finally {
                server2.stop(0);
            }
        } finally {
            server.stop(0);
        }
    }

    @Test
    @DisplayName("对端未返回逐条结果的条目保守进待重试；无 items 字段时不拆分")
    void missingItemResultGoesToRetryConservatively() throws Exception {
        Map<String, AtomicInteger> posts = new ConcurrentHashMap<>();
        // 响应只给两条结果（缺 0088007）。
        String response = """
                {"receiptNo":"RCPT-P-MIX","acceptedAt":"2026-12-20 14:30:00","state":"ACCEPTED",
                 "items":[{"sku":"0088005","state":"ACCEPTED"},
                          {"sku":"0088006","state":"ACCEPTED"}]}
                """;
        HttpServer server = startStub(response, posts);
        List<String> events = new ArrayList<>();
        try (LocalStore store = LocalStore.open(tmp.resolve("mix.sqlite"))) {
            DispatchRequestClient client = new DispatchRequestClient(
                    new DispatchRequestClient.ClientConfig(
                            "http://127.0.0.1:" + server.getAddress().getPort() + "/",
                            "T", 3000, 0),
                    new IdempotencyStore(store), PendingNotifier.NOOP,
                    (type, payload) -> {
                        if ("ITEM_RECEIPT".equals(type)) {
                            events.add(payload);
                        }
                    },
                    java.net.http.HttpClient.newHttpClient());
            DispatchRequestClient.SplitSubmitResult result =
                    client.submitWithSplit(threeItemRequest(), "DRAFT-P-v4", "张工");
            assertAll(
                    () -> assertEquals(3, result.itemReceipts().size()),
                    () -> {
                        ItemReceipt missing = result.itemReceipts().stream()
                                .filter(r -> r.sku().equals("0088007")).findFirst().orElseThrow();
                        assertFalse(missing.accepted(), "未返回结果的条目不静默当成功");
                        assertTrue(missing.failureReason().contains("保守置待重试"),
                                missing.failureReason());
                    },
                    () -> assertNotNull(result.retryPart()),
                    () -> assertEquals(1, result.retryPart().items().size()));
        } finally {
            server.stop(0);
        }

        // 无 items 字段：不拆分（单级结果照旧）。
        HttpServer plain = startStub("""
                {"receiptNo":"RCPT-P-PLAIN","acceptedAt":"2026-12-20 14:35:00","state":"ACCEPTED"}
                """, posts);
        try (LocalStore store = LocalStore.open(tmp.resolve("plain.sqlite"))) {
            DispatchRequestClient client = new DispatchRequestClient(
                    new DispatchRequestClient.ClientConfig(
                            "http://127.0.0.1:" + plain.getAddress().getPort() + "/",
                            "T", 3000, 0),
                    new IdempotencyStore(store), PendingNotifier.NOOP, null,
                    java.net.http.HttpClient.newHttpClient());
            DispatchRequestClient.SplitSubmitResult result =
                    client.submitWithSplit(threeItemRequest(), "DRAFT-P-v5", "张工");
            assertAll(
                    () -> assertTrue(result.base().ok()),
                    () -> assertTrue(result.itemReceipts().isEmpty(), "无逐条结果 → 不拆分"),
                    () -> assertNull(result.retryPart()));
        } finally {
            plain.stop(0);
        }
    }
}