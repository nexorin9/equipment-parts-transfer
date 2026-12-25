package io.hospital.eqparts;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.hospital.eqparts.audit.IdempotencyStore;
import io.hospital.eqparts.audit.LocalStore;
import io.hospital.eqparts.agent.AgentTools;
import io.hospital.eqparts.agent.ToolResult;
import io.hospital.eqparts.shell.AppContext;
import io.hospital.eqparts.shell.LocalHttpServer;
import io.hospital.eqparts.shell.WorkOrderPoller;
import io.hospital.eqparts.writeback.DispatchRequestClient;
import io.hospital.eqparts.writeback.PendingNotifier;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 工作台交互打磨验收（Task 42）：三态接真实失败路径（真实运行复核）+
 * 反馈闭环（递交中禁用 + 进度提示 / 成功含回执号 / 失败含可读原因与重试入口）+
 * 键盘可达（Esc 关抽屉 / 勾选键盘可完成 / focus-visible / 自检记录）+
 * 数值列 tabular-nums 与长件号等宽不溢出。
 */
class WorkbenchStatesTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final Path WEB = Path.of("src/main/resources/web");

    private static String readWeb(String name) throws Exception {
        return Files.readString(WEB.resolve(name), StandardCharsets.UTF_8);
    }

    private static final class Harness implements AutoCloseable {
        final AppContext ctx;
        final LocalHttpServer server;
        final int port;

        Harness(AppContext ctx, LocalHttpServer server, int port) {
            this.ctx = ctx;
            this.server = server;
            this.port = port;
        }

        AppContext ctx() {
            return ctx;
        }

        int port() {
            return port;
        }

        @Override
        public void close() throws Exception {
            server.stop();
            ctx.close();
        }
    }

    private Harness harness(Path tmp) throws Exception {
        LocalStore store = LocalStore.open(tmp.resolve("wb-states.sqlite"));
        DispatchRequestClient writeback = new DispatchRequestClient(
                new DispatchRequestClient.ClientConfig("", "", 3000, 0),
                new IdempotencyStore(store), PendingNotifier.NOOP, null,
                HttpClient.newHttpClient());
        var catalog = AgentTools.standard(
                args -> ToolResult.ok(Map.of()), args -> ToolResult.ok(Map.of()),
                args -> ToolResult.ok(Map.of()), args -> ToolResult.ok(List.of()),
                args -> ToolResult.ok(Map.of("receiptNo", "R")), args -> ToolResult.ok(Map.of()));
        // ITSM 未配置 → 轮询走真实错态路径（slug 驱动窗口文案）。
        WorkOrderPoller poller = new WorkOrderPoller("", "");
        AppContext ctx = new AppContext(store, catalog, writeback, poller, tmp, "file");
        LocalHttpServer server = new LocalHttpServer(ctx);
        int port = server.start(0);
        return new Harness(ctx, server, port);
    }

    private static HttpResponse<String> get(int port, String path) throws Exception {
        return HttpClient.newHttpClient().send(
                HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path)).GET().build(),
                HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
    }

    @Test
    @DisplayName("三态接真实运行：空态（无线程）/ 错态（ITSM 未配置真实 slug + 中文文案）/ 加载态（busyThreads 在途）")
    void threeStatesOnRealRun(@org.junit.jupiter.api.io.TempDir Path tmp) throws Exception {
        try (Harness h = harness(tmp)) {
            // 空态：真实运行下还没有线程。
            JsonNode state = MAPPER.readTree(get(h.port(), "/api/state").body());
            assertAll(
                    () -> assertEquals(0, state.get("threads").size(), "空态：还没有线程"),
                    () -> assertTrue(state.has("poll"), "状态含轮询结果"));

            // 错态：ITSM 未配置 → 轮询错态带真实 slug + 中文文案指向下一步。
            HttpResponse<String> poll = get(h.port(), "/api/poll");
            String pollBody = poll.body();
            assertTrue(pollBody.contains("problemSlug") || pollBody.contains("poll"),
                    "错态响应带 slug：" + pollBody);
            // /api/state 的 poll 字段暴露错态（DesktopShellTest 同口径，此处复核接线仍在）。
            JsonNode stateAfter = MAPPER.readTree(get(h.port(), "/api/state").body());
            JsonNode pollNode = stateAfter.get("poll");
            assertAll(
                    () -> assertFalse(pollNode.path("problemSlug").asText("").isBlank(),
                            "错态来自真实未配置路径"),
                    () -> assertTrue(pollNode.path("hint").asText("").contains("信息科")
                                    || pollNode.path("hint").asText("").contains("重试"),
                            "错态文案指向下一步动作：" + pollNode.path("hint").asText()));

            // 加载态：busyThreads 反映真实在途请求（AppContext 暴露）。
            assertAll(
                    () -> assertTrue(h.ctx().busyThreads instanceof java.util.Set),
                    () -> assertEquals(0, h.ctx().busyThreads.size(), "空闲时无在途"));

            // 页面服务真实工作台（静态资源 + 三态容器都在）。
            String page = get(h.port(), "/").body();
            assertAll(
                    () -> assertTrue(page.contains("empty-state"), "空态容器"),
                    () -> assertTrue(page.contains("error-banner"), "错态容器"),
                    () -> assertTrue(page.contains("aria-busy"), "加载态接线"),
                    () -> assertTrue(page.contains("draft-rows") || page.contains("draft-empty"),
                            "草稿面板"));
        }
    }

    @Test
    @DisplayName("反馈闭环：递交中按钮禁用 + 进度提示；成功提示含回执号；失败含可读原因与重试入口")
    void feedbackLoopWired() throws Exception {
        String app = readWeb("app.js");
        String html = readWeb("index.html");
        assertAll(
                // 递交中：禁用 + aria-busy + 进度文案「递交中…」。
                () -> assertTrue(app.contains("submitBtn.disabled = busy"), "递交中按钮禁用"),
                () -> assertTrue(app.contains("递交中…"), "递交中进度提示"),
                () -> assertTrue(app.contains("aria-busy"), "aria-busy 接线"),
                // 成功：提示含回执号。
                () -> assertTrue(app.contains("递交成功，回执号"), "成功提示含回执号"),
                // 失败：可读原因 + 重试入口。
                () -> assertTrue(app.contains("递交未完成"), "失败提示含原因"),
                () -> assertTrue(app.contains("rejectionReason") || app.contains("gate.reason"),
                        "失败原因来自闸门/拒绝"),
                () -> assertTrue(app.contains("可重试") || app.contains("retry-poll"),
                        "失败有重试入口"),
                () -> assertTrue(app.contains("error-slug"), "错态展示真实 problemSlug"),
                // 递交按钮与错误横幅重试在页面里。
                () -> assertTrue(html.contains("data-action=\"submit\""), "递交按钮"),
                () -> assertTrue(html.contains("data-action=\"retry-poll\""), "重试入口按钮"));
    }

    @Test
    @DisplayName("键盘可达：Esc 关抽屉已注册 + 勾选框有可访问名 + focus-visible + 自检记录")
    void keyboardReachable() throws Exception {
        String app = readWeb("app.js");
        String css = readWeb("workbench.css");
        assertAll(
                // Esc 处理已注册（关闭手工录入 / 收起草稿面板）+ 自检标志。
                () -> assertTrue(app.contains("addEventListener('keydown'"), "keydown 监听"),
                () -> assertTrue(app.contains("Escape"), "Esc 键处理"),
                () -> assertTrue(app.contains("__wbEscHandler"), "键盘自检记录标志"),
                () -> assertTrue(app.contains("toggleManual(false)"), "Esc 关抽屉"),
                // 勾选可键盘完成：checkbox 原生 + aria-label「确认条目」。
                () -> assertTrue(app.contains("确认条目"), "勾选框有可访问名"),
                () -> assertTrue(app.contains("type=\"checkbox\"") || app.contains("checkbox"),
                        "勾选走原生 checkbox（空格切换）"),
                // focus-visible 样式存在。
                () -> assertTrue(css.contains(":focus-visible"), "focus-visible 规则"),
                // 数值列 tabular-nums + 长件号等宽不溢出。
                () -> assertTrue(css.contains("tabular-nums"), "数值列 tabular-nums"),
                () -> assertTrue(css.contains("--font-mono"), "等宽字体令牌"),
                () -> assertTrue(css.contains("text-overflow: ellipsis"), "长内容不溢出"));
    }

    @Test
    @DisplayName("页面内自检（?audit=1）记录键盘可达与七态：capture 脚本产出 ui-audit.json")
    void inPageAuditRecordsKeyboard() throws Exception {
        String app = readWeb("app.js");
        // 自检输出含键盘记录块（capture-workbench.mjs 在真实 Chrome 里跑 ?audit=1
        // 落 reports/ui-audit.json——本测试守住接线不回归）。
        assertAll(
                () -> assertTrue(app.contains("keyboard: {"), "自检含 keyboard 块"),
                () -> assertTrue(app.contains("escHandlerRegistered"), "记录 Esc 已注册"),
                () -> assertTrue(app.contains("checkboxesLabeled"), "记录勾选框可访问名"),
                () -> assertTrue(app.contains("focusVisibleRule"), "记录 focus-visible"),
                () -> assertTrue(app.contains("tabbableCount"), "记录可 Tab 元素计数"),
                () -> assertTrue(app.contains("sevenStates"), "七态自检仍在"));
    }
}