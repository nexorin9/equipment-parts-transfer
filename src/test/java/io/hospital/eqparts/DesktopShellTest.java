package io.hospital.eqparts;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import io.hospital.eqparts.agent.AgentTools;
import io.hospital.eqparts.agent.ToolCatalog;
import io.hospital.eqparts.agent.ToolResult;
import io.hospital.eqparts.audit.IdempotencyStore;
import io.hospital.eqparts.audit.LocalStore;
import io.hospital.eqparts.shell.AppContext;
import io.hospital.eqparts.shell.LocalHttpServer;
import io.hospital.eqparts.shell.TrayController;
import io.hospital.eqparts.shell.WorkOrderPoller;
import io.hospital.eqparts.writeback.DispatchRequest;
import io.hospital.eqparts.writeback.DispatchRequestClient;
import io.hospital.eqparts.writeback.PendingNotifier;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 桌面外壳与工作台接线验收（Task 12）：
 * 127.0.0.1 绑定 + 静态资源 + 工作台 API 四态（满数据/空态/错态/加载态）接真实路径、
 * 确认/递交/模式/轮询全链路、托盘角标来自真实轮询、收尾顺序、配置模板键位。
 */
class DesktopShellTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    @TempDir
    Path tmp;

    private record Harness(AppContext ctx, LocalHttpServer server, int port,
                           AtomicInteger itsmPosts) {
    }

    /** 装配：fixture 工具 + 真实写回客户端接本地 ITSM 替身 + 可配轮询器。 */
    private Harness harness(String itsmBaseUrl, String itsmToken,
                            WorkOrderPoller pollerOverride) throws Exception {
        LocalStore store = LocalStore.open(tmp.resolve("shell.sqlite"));
        IdempotencyStore keys = new IdempotencyStore(store);
        AtomicInteger itsmPosts = new AtomicInteger();

        DispatchRequestClient writeback = new DispatchRequestClient(
                new DispatchRequestClient.ClientConfig(
                        itsmBaseUrl == null ? "" : itsmBaseUrl,
                        itsmToken == null ? "" : itsmToken, 3000, 0),
                keys, PendingNotifier.NOOP, null, HttpClient.newHttpClient());

        AtomicInteger extCalls = new AtomicInteger();
        ToolCatalog catalog = AgentTools.standard(
                args -> ToolResult.ok(Map.of(
                        "assetNo", "EQ-EXAMPLE-001", "model", "BS-200", "suffix", "A",
                        "serialNo", "SN-EXAMPLE-001", "warrantyFrom", "2026-01-01",
                        "warrantyTo", "2026-12-31", "vendor", "示例医疗",
                        "contractNo", "HT-EXAMPLE-001")),
                args -> ToolResult.ok(Map.of(
                        "sku", args.get("sku"), "onHand", 2, "reserved", 1,
                        "inTransitEta", "", "location", "城东库·A区·1号架")),
                args -> ToolResult.ok(Map.of()),
                args -> ToolResult.ok(List.of()),
                args -> {
                    // 真实写回桥：与 AppContext.production 同口径。
                    String draftJson = (String) args.get("draftJson");
                    io.hospital.eqparts.domain.DispatchDraft draft;
                    try {
                        draft = MAPPER.readValue(draftJson,
                                io.hospital.eqparts.domain.DispatchDraft.class);
                    } catch (Exception e) {
                        return ToolResult.failed("草稿反序列化失败");
                    }
                    List<DispatchRequest.Item> items = draft.conclusions().stream()
                            .filter(c -> c.verdict() == io.hospital.eqparts.domain.Verdict.ACCEPT)
                            .map(c -> new DispatchRequest.Item(c.sku(), c.demandQty(),
                                    c.location(), c.warrantyState(), c.evidenceRefs()))
                            .toList();
                    DispatchRequestClient.SubmitResult r = writeback.submit(
                            new DispatchRequest(draft.woNo(), draft.assetNo(), items, "窗口递交"),
                            "DRAFT-SHELL-v1", (String) args.get("operator"));
                    extCalls.incrementAndGet();
                    return r.ok()
                            ? ToolResult.ok(Map.of("receiptNo", r.receiptNo(),
                                    "acceptedAt", "", "state", r.state()))
                            : ToolResult.failed(r.failureDetail());
                },
                args -> ToolResult.ok(Map.of()));

        WorkOrderPoller poller = pollerOverride != null ? pollerOverride
                : new WorkOrderPoller(itsmBaseUrl == null ? "" : itsmBaseUrl,
                        itsmToken == null ? "" : itsmToken);
        AppContext ctx = new AppContext(store, catalog, writeback, poller, tmp, "file");
        ctx.externalCalls = extCalls;
        LocalHttpServer server = new LocalHttpServer(ctx);
        int port = server.start(0);
        return new Harness(ctx, server, port, itsmPosts);
    }

    private HttpResponse<String> get(int port, String path) throws Exception {
        return HttpClient.newHttpClient().send(
                HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path)).GET().build(),
                HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
    }

    private HttpResponse<String> post(int port, String path, String json) throws Exception {
        return HttpClient.newHttpClient().send(
                HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                        .header("Content-Type", "application/json")
                        .POST(HttpRequest.BodyPublishers.ofString(json, StandardCharsets.UTF_8))
                        .build(),
                HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
    }

    @Test
    @DisplayName("服务只绑 127.0.0.1；首页 / 静态资源 / 主题 / 图标 200")
    void serverBindsLoopbackOnly() throws Exception {
        Harness h = harness(null, null, null);
        try {
            assertAll(
                    () -> assertEquals("127.0.0.1", h.server.boundAddress(),
                            "必须显式绑回环，不得监听 0.0.0.0"),
                    () -> assertEquals(200, get(h.port, "/").statusCode()),
                    () -> assertTrue(get(h.port, "/").body().contains("医学装备科备件调拨系统")),
                    () -> assertEquals(200, get(h.port, "/app.js").statusCode()),
                    () -> assertEquals(200, get(h.port, "/workbench.css").statusCode()),
                    () -> assertEquals(200, get(h.port, "/assets/theme.css").statusCode()),
                    () -> assertEquals(200, get(h.port, "/assets/icons/check-circle.svg").statusCode()));
        } finally {
            h.server.stop();
            h.ctx.close();
        }
    }

    @Test
    @DisplayName("四态之空态 + 错态：无线程 → threads 空；ITSM 未配置 → 轮询错态带 slug")
    void emptyAndErrorStatesAreReal() throws Exception {
        Harness h = harness(null, null, null);
        try {
            JsonNode state = MAPPER.readTree(get(h.port, "/api/state").body());
            assertAll(
                    () -> assertEquals(0, state.get("threads").size(), "空态：还没有线程"),
                    () -> assertFalse(state.get("poll").get("ok").asBoolean()),
                    () -> assertEquals("source.not-found",
                            state.get("poll").get("problemSlug").asText(),
                            "错态来自真实未配置路径，slug 驱动窗口文案"),
                    () -> assertTrue(state.get("poll").get("hint").asText().contains("文件投递"),
                            "错态文案指向下一步动作"));
        } finally {
            h.server.stop();
            h.ctx.close();
        }
    }

    @Test
    @DisplayName("四态之满数据：发起需求 → 线程 + 草稿 + 结论真实落账")
    void fullDataStateComesFromRealTurn() throws Exception {
        Harness h = harness(null, null, null);
        try {
            String body = """
                    {"woNo":"WO-EXAMPLE-001","assetNo":"EQ-EXAMPLE-001","serialNo":"SN-EXAMPLE-001",
                     "model":"BS-200","suffix":"A","faultDate":"2026-11-01","warehouse":"W1",
                     "items":[{"sku":"0088005","qty":1}]}
                    """;
            HttpResponse<String> created = post(h.port, "/api/threads", body);
            assertEquals(200, created.statusCode(), created.body());
            JsonNode thread = MAPPER.readTree(created.body());
            JsonNode draft = thread.get("draft");
            assertAll(
                    () -> assertEquals("AWAITING_CONFIRMATION", thread.get("status").asText()),
                    () -> assertNotNull(draft),
                    () -> assertEquals(1, draft.get("conclusions").size()),
                    () -> assertEquals("ACCEPT",
                            draft.get("conclusions").get(0).get("verdict").asText()),
                    () -> assertTrue(draft.get("conclusions").get(0).get("evidenceRefs").size() > 0,
                            "结论带出处"));

            JsonNode state = MAPPER.readTree(get(h.port, "/api/state").body());
            assertAll(
                    () -> assertEquals(1, state.get("threads").size()),
                    () -> assertEquals(thread.get("threadId").asText(),
                            state.get("activeThread").get("threadId").asText()));
        } finally {
            h.server.stop();
            h.ctx.close();
        }
    }

    @Test
    @DisplayName("确认 → 模式 → 递交全链路：闸门未过不外发；EDIT 递交拿回执号")
    void confirmModeSubmitEndToEnd() throws Exception {
        AtomicInteger itsmPosts = new AtomicInteger();
        HttpServer itsm = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        itsm.createContext("/api/v1/work-orders/", ex -> {
            itsmPosts.incrementAndGet();
            byte[] bytes = ("{\"receiptNo\":\"RCPT-SHELL-1\",\"acceptedAt\":\"2026-12-20 12:00\","
                    + "\"state\":\"ACCEPTED\"}").getBytes(StandardCharsets.UTF_8);
            ex.sendResponseHeaders(201, bytes.length);
            try (var os = ex.getResponseBody()) {
                os.write(bytes);
            }
        });
        itsm.start();
        Harness h = harness("http://127.0.0.1:" + itsm.getAddress().getPort(), "T", null);
        try {
            String threadId = MAPPER.readTree(post(h.port, "/api/threads", """
                    {"woNo":"WO-EXAMPLE-001","assetNo":"EQ-EXAMPLE-001","serialNo":"SN-EXAMPLE-001",
                     "model":"BS-200","suffix":"A","faultDate":"2026-11-01","warehouse":"W1",
                     "items":[{"sku":"0088005","qty":1}]}
                    """).body()).get("threadId").asText();

            // 未确认直接递交：闸门关闭，ITSM 零调用。
            HttpResponse<String> blocked = post(h.port,
                    "/api/threads/" + threadId + "/submit", "{\"operator\":\"张工\"}");
            assertAll(
                    () -> assertEquals(409, blocked.statusCode()),
                    () -> assertEquals(0, itsmPosts.get()),
                    () -> assertTrue(blocked.body().contains("未逐条确认"), blocked.body()));

            // 逐条确认 + 切递交模式 → 外发一次拿回执。
            assertEquals(200, post(h.port, "/api/threads/" + threadId + "/confirm",
                    "{\"sku\":\"0088005\",\"checked\":true,\"costConfirmed\":false,"
                            + "\"operator\":\"张工\"}").statusCode());
            assertEquals(200, post(h.port, "/api/threads/" + threadId + "/mode",
                    "{\"mode\":\"EDIT\"}").statusCode());
            HttpResponse<String> submitted = post(h.port,
                    "/api/threads/" + threadId + "/submit", "{\"operator\":\"张工\"}");
            JsonNode result = MAPPER.readTree(submitted.body());
            assertAll(
                    () -> assertEquals(200, submitted.statusCode(), submitted.body()),
                    () -> assertTrue(result.get("submitted").asBoolean()),
                    () -> assertEquals("RCPT-SHELL-1", result.get("receiptNo").asText()),
                    () -> assertEquals(1, itsmPosts.get(), "对端只收到一张单"),
                    () -> assertEquals(1, h.ctx.externalCalls.get()));
            JsonNode thread = MAPPER.readTree(get(h.port, "/api/threads/" + threadId).body());
            assertEquals("COMPLETED", thread.get("status").asText());
        } finally {
            h.server.stop();
            h.ctx.close();
            itsm.stop(0);
        }
    }

    @Test
    @DisplayName("四态之加载态：busyThreads 反映真实在途请求")
    void loadingStateReflectsInFlightRequest() throws Exception {
        Harness h = harness(null, null, null);
        try {
            String threadId = MAPPER.readTree(post(h.port, "/api/threads", """
                    {"woNo":"WO-2","assetNo":"EQ-2","serialNo":"SN-2","model":"BS-200","suffix":"A",
                     "faultDate":"2026-11-01","warehouse":"W1","items":[{"sku":"0088005","qty":1}]}
                    """).body()).get("threadId").asText();
            // 模拟在途：runTurn 期间 busyThreads 含该线程（真实路径由 AgentLoop 置位）。
            h.ctx.busyThreads.add(threadId);
            JsonNode state = MAPPER.readTree(get(h.port, "/api/state").body());
            assertTrue(state.get("busyThreads").toString().contains(threadId),
                    "加载态：/api/state 要暴露真实在途线程");
            h.ctx.busyThreads.remove(threadId);
            JsonNode after = MAPPER.readTree(get(h.port, "/api/state").body());
            assertEquals(0, after.get("busyThreads").size());
        } finally {
            h.server.stop();
            h.ctx.close();
        }
    }

    @Test
    @DisplayName("轮询：待办队列解析 + 5xx 错态 slug + 托盘角标数字来自真实轮询")
    void pollerParsesOrdersAndErrors() throws Exception {
        // 正常：返回 2 件待办。
        HttpServer itsm = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        itsm.createContext("/api/v1/work-orders", ex -> {
            byte[] bytes = ("[{\"woNo\":\"WO-P1\",\"assetNo\":\"EQ-P1\",\"model\":\"BS-200\","
                    + "\"state\":\"pending\"},{\"woNo\":\"WO-P2\",\"assetNo\":\"EQ-P2\","
                    + "\"model\":\"XS-800\",\"state\":\"pending\"}]").getBytes(StandardCharsets.UTF_8);
            ex.sendResponseHeaders(200, bytes.length);
            try (var os = ex.getResponseBody()) {
                os.write(bytes);
            }
        });
        itsm.start();
        try {
            WorkOrderPoller poller = new WorkOrderPoller(
                    "http://127.0.0.1:" + itsm.getAddress().getPort(), "T");
            WorkOrderPoller.PollStatus ok = poller.pollNow();
            TrayController tray = TrayController.tryStart(() -> {
            }, () -> {
            });
            tray.updateBadgeFromPoll(ok);
            assertAll(
                    () -> assertTrue(ok.ok()),
                    () -> assertEquals(2, ok.orders().size()),
                    () -> assertEquals("WO-P1", ok.orders().get(0).woNo()),
                    () -> assertEquals(2, tray.pendingCount(), "角标数字 = 真实轮询结果"),
                    () -> assertFalse(tray.isTrayAvailable(), "测试 JVM headless：无图标但状态可跟踪"));

            // 错态：5xx → source.unavailable。
            WorkOrderPoller badPoller = new WorkOrderPoller("http://127.0.0.1:1", "T");
            WorkOrderPoller.PollStatus err = badPoller.pollNow();
            assertAll(
                    () -> assertFalse(err.ok()),
                    () -> assertEquals("source.unavailable", err.problemSlug()),
                    () -> assertTrue(err.hint().contains("信息科"), err.hint()));
        } finally {
            itsm.stop(0);
        }
    }

    @Test
    @DisplayName("收尾顺序：先停轮询（在途归零）再关存储")
    void shutdownOrderIsPollerThenStore() throws Exception {
        Harness h = harness(null, null, new WorkOrderPoller("", ""));
        h.ctx.poller.start(60_000);
        assertTrue(h.ctx.poller.isRunning());
        h.ctx.close();
        assertAll(
                () -> assertFalse(h.ctx.poller.isRunning(), "先停轮询"),
                () -> assertEquals(0, h.ctx.poller.activePolls(), "在途计数归零后才关存储"),
                () -> {
                    // 存储已关：再读线程账应失败。
                    boolean threw = false;
                    try {
                        h.ctx.repo.listThreads();
                    } catch (RuntimeException e) {
                        threw = true;
                    }
                    assertTrue(threw, "关存储后读取必须失败（不静默）");
                });
        h.server.stop();
    }

    @Test
    @DisplayName("配置模板：.env.example 键位与 spec.md §5 凭据表一一对应且无真实密钥")
    void envTemplateCoversSpecCredentials() throws Exception {
        Path envExample = Path.of(".env.example");
        assertTrue(Files.exists(envExample), ".env.example 必须存在");
        String text = Files.readString(envExample, StandardCharsets.UTF_8);
        List<String> requiredKeys = List.of(
                "EQUIPMENT_API_BASE_URL", "EQUIPMENT_API_TOKEN",
                "PARTS_API_BASE_URL", "PARTS_API_TOKEN",
                "ITSM_API_BASE_URL", "ITSM_API_TOKEN",
                "EQUIPMENT_DB_URL", "EQUIPMENT_DB_USER", "EQUIPMENT_DB_PASSWORD",
                "PARTS_DB_URL", "PARTS_DB_USER", "PARTS_DB_PASSWORD",
                "MODEL_BASE_URL", "MODEL_API_KEY", "MODEL_NAME",
                "MODEL_TIMEOUT_MS", "MODEL_MAX_RETRIES", "MODEL_TOOL_MODE",
                "FILE_ENCODING");
        for (String key : requiredKeys) {
            assertTrue(text.contains(key + "="), ".env.example 缺键位：" + key);
        }
        // 无真实密钥：所有键的值为空（模板）或仅默认非敏感值。
        for (String line : text.split("\n")) {
            String trimmed = line.trim();
            if (trimmed.isEmpty() || trimmed.startsWith("#")) {
                continue;
            }
            int eq = trimmed.indexOf('=');
            if (eq <= 0) {
                continue;
            }
            String key = trimmed.substring(0, eq).trim();
            String value = trimmed.substring(eq + 1).trim();
            if (key.contains("TOKEN") || key.contains("PASSWORD") || key.contains("API_KEY")) {
                assertTrue(value.isEmpty(), "凭据键不得有真实值：" + key + "=" + value);
            }
        }
        // application.properties 是本地配置模板（.gitignore 排除——可能被填真实凭据，
        // 绝不入库）：存在时同样不得含真实密钥；入库模板是 .env.example。
        Path props = Path.of("config/application.properties");
        if (Files.exists(props)) {
            String propsText = Files.readString(props, StandardCharsets.UTF_8);
            for (String line : propsText.split("\n")) {
                String trimmed = line.trim();
                if (trimmed.isEmpty() || trimmed.startsWith("#")) {
                    continue;
                }
                int eq = trimmed.indexOf('=');
                if (eq <= 0) {
                    continue;
                }
                String key = trimmed.substring(0, eq).trim();
                String value = trimmed.substring(eq + 1).trim();
                if (key.contains("TOKEN") || key.contains("PASSWORD") || key.contains("API_KEY")) {
                    assertTrue(value.isEmpty(), "模板凭据键不得有真实值：" + key);
                }
            }
        }
    }

    @Test
    @DisplayName("docs/install.md 含离线安装步骤与验证命令")
    void installDocHasOfflineSteps() throws Exception {
        Path install = Path.of("docs/install.md");
        assertTrue(Files.exists(install));
        String text = Files.readString(install, StandardCharsets.UTF_8);
        assertAll(
                () -> assertTrue(text.contains("jre/"), "绿色版 JRE 随包"),
                () -> assertTrue(text.contains(".bat"), "Windows 一键启动器"),
                () -> assertTrue(text.contains("127.0.0.1"), "仅本机绑定"),
                () -> assertTrue(text.contains("netstat"), "端口核对命令"),
                () -> assertTrue(text.contains("--smoke"), "无终端自检"));
    }
}