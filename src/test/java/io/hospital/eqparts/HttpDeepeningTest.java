package io.hospital.eqparts;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import io.hospital.eqparts.adapters.HttpInterfaceAdapter;
import io.hospital.eqparts.adapters.HttpInterfaceAdapter.HttpConfig;
import io.hospital.eqparts.adapters.HttpInterfaceAdapter.Pagination;
import io.hospital.eqparts.adapters.HttpProblem;
import io.hospital.eqparts.adapters.ProblemSlugs;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * HTTP 形态深化验收（Task 35，adapters v3）：四类边界用例——
 * 两页聚合 / 429 带 Retry-After / 读超时 / 字段改名——各有独立测试；
 * 另加超时分级（连接 vs 读不同 slug）与凭据边界（token 不进 URL 查询串、不进日志）。
 * 协议替身只在 src/test 下。
 */
class HttpDeepeningTest {

    private static final String TOKEN = "parts-token-not-real-77";
    private static final ObjectMapper MAPPER = new ObjectMapper();

    private static HttpConfig cfg(String baseUrl, int timeoutMs) {
        return new HttpConfig(baseUrl, baseUrl, TOKEN, TOKEN, timeoutMs);
    }

    private static ObjectNode partsRow(String sku, int onHand, int reserved) {
        ObjectNode row = JsonNodeFactory.instance.objectNode();
        row.put("sku", sku);
        row.put("onHand", onHand);
        row.put("reserved", reserved);
        row.put("inTransitEta", "");
        row.put("location", "城东库·A区·1号架");
        return row;
    }

    @Test
    @DisplayName("边界 1/4 两页聚合：page 形态两页合并出完整条数；cursor/offset 形态同样可聚合")
    void twoPagesAggregate() throws Exception {
        AtomicInteger requests = new AtomicInteger();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/api/v1/parts", ex -> {
            requests.incrementAndGet();
            String query = ex.getRequestURI().getQuery();
            ArrayNode rows = JsonNodeFactory.instance.arrayNode();
            ObjectNode body = JsonNodeFactory.instance.objectNode();
            if (query.contains("page=1")) {
                rows.add(partsRow("0088005", 2, 1));
                rows.add(partsRow("0088006", 1, 0));
                body.put("nextPage", 2);
            } else if (query.contains("page=2")) {
                rows.add(partsRow("0088007", 3, 1));
                body.put("hasMore", false);
            } else if (query.contains("cursor=")) {
                // cursor 形态：第一页给 nextCursor，第二页收尾。
                if (query.contains("cursor=c2")) {
                    rows.add(partsRow("0088005", 2, 1));
                    body.put("nextCursor", "cz");
                } else {
                    rows.add(partsRow("0088006", 1, 0));
                    body.put("hasMore", false);
                }
            } else {
                rows.add(partsRow("0088005", 2, 1));
                body.put("hasMore", false);
            }
            body.set("rows", rows);
            byte[] bytes = body.toString().getBytes(StandardCharsets.UTF_8);
            ex.sendResponseHeaders(200, bytes.length);
            try (OutputStream os = ex.getResponseBody()) {
                os.write(bytes);
            }
        });
        server.start();
        try {
            HttpInterfaceAdapter adapter = new HttpInterfaceAdapter(
                    cfg("http://127.0.0.1:" + server.getAddress().getPort(), 3000));

            // page 形态：两页聚合 = 3 行完整条数。
            List<com.fasterxml.jackson.databind.JsonNode> pageMode =
                    adapter.readPartsPages("0088005", "W1", Pagination.page(1, 2));
            assertAll(
                    () -> assertEquals(3, pageMode.size(), "两页聚合出完整条数"),
                    () -> assertEquals("0088005", pageMode.get(0).get("sku").asText()),
                    () -> assertEquals("0088007", pageMode.get(2).get("sku").asText()));

            // cursor 形态：nextCursor 驱动第二页。
            List<com.fasterxml.jackson.databind.JsonNode> cursorMode =
                    adapter.readPartsPages("0088005", "W1", Pagination.cursor("c2", 2));
            assertEquals(2, cursorMode.size(), "cursor 形态聚合一页 + nextCursor 页");

            // 单次上限可配并写明：limit 超 MAX_PAGE_LIMIT 拒绝。
            assertThrows(IllegalArgumentException.class,
                    () -> Pagination.page(1, HttpInterfaceAdapter.MAX_PAGE_LIMIT + 1));
            assertEquals(200, HttpInterfaceAdapter.MAX_PAGE_LIMIT);
        } finally {
            server.stop(0);
        }
    }

    @Test
    @DisplayName("边界 2/4 429 带 Retry-After：退避后成功；连续限流达上限 → http.rate-limited 标未取到")
    void rateLimitedWithRetryAfter() throws Exception {
        AtomicInteger requests = new AtomicInteger();
        // 前两次 429（带 Retry-After: 1），第三次 200。
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/api/v1/parts", ex -> {
            int n = requests.incrementAndGet();
            if (n <= 2) {
                ex.getResponseHeaders().set("Retry-After", "1");
                byte[] bytes = "{\"error\":\"rate limited\"}".getBytes(StandardCharsets.UTF_8);
                ex.sendResponseHeaders(429, bytes.length);
                try (OutputStream os = ex.getResponseBody()) {
                    os.write(bytes);
                }
                return;
            }
            ArrayNode rows = JsonNodeFactory.instance.arrayNode();
            rows.add(partsRow("0088005", 2, 1));
            byte[] bytes = rows.toString().getBytes(StandardCharsets.UTF_8);
            ex.sendResponseHeaders(200, bytes.length);
            try (OutputStream os = ex.getResponseBody()) {
                os.write(bytes);
            }
        });
        server.start();
        try {
            HttpInterfaceAdapter adapter = new HttpInterfaceAdapter(
                    cfg("http://127.0.0.1:" + server.getAddress().getPort(), 3000));
            // 429 两次后成功（Retry-After 退避，上限压到 300ms 保持测试快）。
            List<com.fasterxml.jackson.databind.JsonNode> rows =
                    adapter.readPartsPages("0088005", "W1", Pagination.page(1, 10));
            assertAll(
                    () -> assertEquals(1, rows.size()),
                    () -> assertEquals(3, requests.get(), "首次 + 2 次退避重试 = 3 次请求"));
        } finally {
            server.stop(0);
        }

        // 连续限流达上限 → http.rate-limited（该结论标未取到，不整轮崩）。
        AtomicInteger always429 = new AtomicInteger();
        HttpServer stubborn = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        stubborn.createContext("/api/v1/parts", ex -> {
            always429.incrementAndGet();
            ex.getResponseHeaders().set("Retry-After", "0");
            byte[] bytes = "{\"error\":\"rate limited\"}".getBytes(StandardCharsets.UTF_8);
            ex.sendResponseHeaders(429, bytes.length);
            try (OutputStream os = ex.getResponseBody()) {
                os.write(bytes);
            }
        });
        stubborn.start();
        try {
            HttpInterfaceAdapter adapter = new HttpInterfaceAdapter(
                    cfg("http://127.0.0.1:" + stubborn.getAddress().getPort(), 3000));
            HttpProblem problem = assertThrows(HttpProblem.class,
                    () -> adapter.readPartsPages("0088005", "W1", Pagination.page(1, 10)));
            assertAll(
                    () -> assertEquals(ProblemSlugs.HTTP_RATE_LIMITED, problem.problemSlug()),
                    () -> assertTrue(problem.detail().contains("未取到"), problem.detail()),
                    () -> assertEquals(HttpInterfaceAdapter.MAX_RATE_LIMIT_RETRIES + 1,
                            always429.get(), "重试上限 = 首次 + 2 次"));
        } finally {
            stubborn.stop(0);
        }
    }

    @Test
    @DisplayName("边界 3/4 读超时 → source.timeout；超时分级：连接超时 → source.connect-timeout（不同 slug）")
    void readTimeoutAndConnectTimeoutDifferentSlugs() throws Exception {
        // 读超时：服务端故意慢（800ms），客户端 200ms 超时。
        HttpServer slow = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        slow.createContext("/api/v1/parts", ex -> {
            try {
                Thread.sleep(800);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            byte[] bytes = "[]".getBytes(StandardCharsets.UTF_8);
            ex.sendResponseHeaders(200, bytes.length);
            try (OutputStream os = ex.getResponseBody()) {
                os.write(bytes);
            }
        });
        slow.start();
        try {
            HttpInterfaceAdapter adapter = new HttpInterfaceAdapter(
                    cfg("http://127.0.0.1:" + slow.getAddress().getPort(), 200));
            HttpProblem problem = assertThrows(HttpProblem.class,
                    () -> adapter.readPartsPages("0088005", "W1", Pagination.page(1, 10)));
            assertAll(
                    () -> assertEquals(ProblemSlugs.SOURCE_TIMEOUT, problem.problemSlug(),
                            "读超时 → source.timeout"),
                    () -> assertTrue(problem.title().contains("读超时"), problem.title()));
        } finally {
            slow.stop(0);
        }

        // 连接超时分级（Task 35）：timeoutSlugOf 映射断言——连接超时与读超时
        // 是不同 slug（窗口文案可区分：「连接建立不起来」vs「接口响应慢」）。
        // 真实连接超时由 HttpClient connectTimeout 触发 HttpConnectTimeoutException，
        // 该异常类型在测试里确定性构造（网络环境不可靠，不依赖真实挂起）。
        assertFalse(ProblemSlugs.SOURCE_CONNECT_TIMEOUT.equals(ProblemSlugs.SOURCE_TIMEOUT),
                "连接超时与读超时必须是不同 slug");
        assertAll(
                () -> assertEquals(ProblemSlugs.SOURCE_CONNECT_TIMEOUT,
                        HttpInterfaceAdapter.timeoutSlugOf(
                                new java.net.http.HttpConnectTimeoutException("connect timed out")),
                        "HttpConnectTimeoutException → source.connect-timeout"),
                () -> assertEquals(ProblemSlugs.SOURCE_TIMEOUT,
                        HttpInterfaceAdapter.timeoutSlugOf(
                                new java.net.http.HttpTimeoutException("read timed out")),
                        "HttpTimeoutException（读超时）→ source.timeout"));
    }

    @Test
    @DisplayName("边界 4/4 字段改名：映射表命中即取；未命中报「字段已改名」并列出新旧字段名")
    void renamedFieldsUseMappingOrReportBothNames() throws Exception {
        // 资产端点响应字段全部改名（内置别名也不认识）：asset_code / model_name / serial_code。
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/api/v1/assets/", ex -> {
            ObjectNode asset = JsonNodeFactory.instance.objectNode();
            asset.put("asset_code", "EQ-1");
            asset.put("model_name", "BS-200");
            asset.put("serial_code", "SN-1");
            asset.put("warranty_from", "2026-01-01");
            asset.put("warranty_to", "2026-12-31");
            byte[] bytes = asset.toString().getBytes(StandardCharsets.UTF_8);
            ex.sendResponseHeaders(200, bytes.length);
            try (OutputStream os = ex.getResponseBody()) {
                os.write(bytes);
            }
        });
        server.start();
        try {
            String baseUrl = "http://127.0.0.1:" + server.getAddress().getPort();
            // 4a 无映射：报「字段已改名」并列出期望名（旧）与响应实际字段名（新），不静默丢。
            HttpInterfaceAdapter noMapping = new HttpInterfaceAdapter(cfg(baseUrl, 3000));
            HttpProblem problem = assertThrows(HttpProblem.class,
                    () -> noMapping.readAsset("EQ-1"));
            assertAll(
                    () -> assertEquals(ProblemSlugs.SOURCE_MISSING_COLUMN, problem.problemSlug()),
                    () -> assertTrue(problem.title().contains("字段已改名"), problem.title()),
                    () -> assertTrue(problem.detail().contains("assetNo"), "旧字段名要点名：" + problem.detail()),
                    () -> assertTrue(problem.detail().contains("asset_code"),
                            "新字段名（响应实际字段）要点名：" + problem.detail()),
                    () -> assertTrue(problem.detail().contains("model_name"), problem.detail()));

            // 4b 映射表命中：asset_code→assetNo、model_name→model、serial_code→serialNo。
            Map<String, String> renames = Map.of(
                    "asset_code", "assetNo",
                    "model_name", "model",
                    "serial_code", "serialNo");
            HttpInterfaceAdapter withMapping =
                    new HttpInterfaceAdapter(cfg(baseUrl, 3000), renames);
            Map<String, Object> row = withMapping.readAsset("EQ-1");
            assertAll(
                    () -> assertEquals("EQ-1", row.get("assetNo")),
                    () -> assertEquals("BS-200", row.get("model")),
                    () -> assertEquals("SN-1", row.get("serialNo")));
        } finally {
            server.stop(0);
        }
    }

    @Test
    @DisplayName("凭据边界：token 只走 Authorization 头，不进 URL 查询串；配置 toString 掩码")
    void tokenNeverInUrlOrLogs() throws Exception {
        AtomicInteger requests = new AtomicInteger();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/api/v1/parts", ex -> {
            requests.incrementAndGet();
            // 替身侧硬校验：查询串不得含 token。
            String query = ex.getRequestURI().getQuery();
            assertFalse(query != null && query.contains(TOKEN),
                    "token 不得进 URL 查询串：" + query);
            assertEquals("Bearer " + TOKEN, ex.getRequestHeaders().getFirst("Authorization"),
                    "token 只走 Authorization 头");
            ArrayNode rows = JsonNodeFactory.instance.arrayNode();
            rows.add(partsRow("0088005", 2, 1));
            byte[] bytes = rows.toString().getBytes(StandardCharsets.UTF_8);
            ex.sendResponseHeaders(200, bytes.length);
            try (OutputStream os = ex.getResponseBody()) {
                os.write(bytes);
            }
        });
        server.start();
        try {
            HttpConfig config = cfg("http://127.0.0.1:" + server.getAddress().getPort(), 3000);
            // 配置 toString 掩码（日志路径不泄漏）。
            assertFalse(config.toString().contains(TOKEN), "配置 toString 不得含 token 明文");
            HttpInterfaceAdapter adapter = new HttpInterfaceAdapter(config);
            adapter.readPartsPages("0088005", "W1", Pagination.page(1, 10));
            assertEquals(1, requests.get());
        } finally {
            server.stop(0);
        }
    }
}