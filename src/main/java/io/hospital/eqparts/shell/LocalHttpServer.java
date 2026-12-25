package io.hospital.eqparts.shell;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import io.hospital.eqparts.adapters.HttpProblem;
import io.hospital.eqparts.agent.AgentLoop;
import io.hospital.eqparts.agent.AgentThreadRecord;
import io.hospital.eqparts.agent.SubmitOutcome;
import io.hospital.eqparts.agent.TurnContext;
import io.hospital.eqparts.binding.SubmitGateEvaluator.ItemConfirmation;
import io.hospital.eqparts.domain.AgentMode;
import io.hospital.eqparts.domain.ConfirmState;
import io.hospital.eqparts.domain.DemandRequest;
import io.hospital.eqparts.domain.DispatchDraft;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 本机工作台 HTTP 服务（Task 12，spec.md §9）：**只绑 127.0.0.1，不对外开端口**。
 *
 * <p>静态资源（classpath:/web/ 的 index.html / workbench.css / app.js / assets）
 * + 工作台 API：线程列表 / 结论 / 草稿 / 确认 / 递交 / 模式切换 / 轮询状态。
 *
 * <p>错误统一形状：{@link HttpProblem} → {problemSlug, title, detail, hint} JSON，
 * 窗口按 slug 映射中文错态文案（四态之「错态」接的是真实失败路径）。
 */
public final class LocalHttpServer {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private final AppContext ctx;
    private HttpServer server;
    private int port = -1;

    public LocalHttpServer(AppContext ctx) {
        this.ctx = ctx;
    }

    /** 启动；port=0 表示自动端口。返回实际端口。 */
    public int start(int requestedPort) throws IOException {
        // 显式绑回环地址：本服务永不监听 0.0.0.0（spec.md §9 硬边界）。
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", requestedPort), 0);
        server.createContext("/", this::route);
        server.setExecutor(null); // 默认单线程派发；本地单用户够用
        server.start();
        port = server.getAddress().getPort();
        return port;
    }

    public int port() {
        return port;
    }

    /** 实际绑定的地址（测试断言：只绑 127.0.0.1，不对外开端口）。 */
    public String boundAddress() {
        if (server == null) {
            return null;
        }
        return ((InetSocketAddress) server.getAddress()).getHostString();
    }

    public void stop() {
        if (server != null) {
            server.stop(0);
        }
    }

    private void route(HttpExchange exchange) throws IOException {
        String path = exchange.getRequestURI().getPath();
        String method = exchange.getRequestMethod();
        try {
            if (path.startsWith("/api/")) {
                routeApi(exchange, path, method);
            } else {
                routeStatic(exchange, path);
            }
        } catch (HttpProblem problem) {
            sendJson(exchange, statusFor(problem.problemSlug()), problemBody(problem));
        } catch (io.hospital.eqparts.agent.IllegalThreadTransitionException e) {
            sendJson(exchange, 409, Map.of("error", e.getMessage()));
        } catch (IllegalArgumentException e) {
            sendJson(exchange, 400, Map.of("error", e.getMessage()));
        } catch (RuntimeException e) {
            sendJson(exchange, 500, Map.of("error", "内部错误：" + e.getMessage(),
                    "hint", "请把错误信息报给信息科"));
        } finally {
            exchange.close();
        }
    }

    private static int statusFor(String slug) {
        return switch (slug) {
            case "source.not-found" -> 404;
            case "source.unauthorized" -> 401;
            case "source.unavailable", "source.timeout" -> 503;
            case "source.connect-timeout" -> 504;
            case "http.rate-limited" -> 429;
            case "source.missing-column", "source.corrupt", "source.empty" -> 422;
            default -> 500;
        };
    }

    private static Map<String, Object> problemBody(HttpProblem problem) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("problemSlug", problem.problemSlug());
        body.put("title", problem.title());
        body.put("detail", problem.detail());
        body.put("hint", problem.hint());
        return body;
    }

    // ------------------------------------------------------------------
    // 静态资源
    // ------------------------------------------------------------------

    private void routeStatic(HttpExchange exchange, String path) throws IOException {
        String resource = path.equals("/") ? "/web/index.html" : "/web" + path;
        InputStream in = LocalHttpServer.class.getResourceAsStream(resource);
        if (in == null) {
            sendJson(exchange, 404, Map.of("error", "资源不存在：" + path));
            return;
        }
        byte[] bytes = in.readAllBytes();
        String type = switch (resource.substring(resource.lastIndexOf('.'))) {
            case ".html" -> "text/html; charset=utf-8";
            case ".css" -> "text/css; charset=utf-8";
            case ".js" -> "application/javascript; charset=utf-8";
            case ".svg" -> "image/svg+xml";
            case ".json" -> "application/json; charset=utf-8";
            case ".png" -> "image/png";
            default -> "application/octet-stream";
        };
        exchange.getResponseHeaders().set("Content-Type", type);
        exchange.sendResponseHeaders(200, bytes.length);
        try (OutputStream os = exchange.getResponseBody()) {
            os.write(bytes);
        }
    }

    // ------------------------------------------------------------------
    // API
    // ------------------------------------------------------------------

    private void routeApi(HttpExchange exchange, String path, String method) throws IOException {
        if (path.equals("/api/state") && method.equals("GET")) {
            sendJson(exchange, 200, stateBody());
            return;
        }
        if (path.equals("/api/threads") && method.equals("POST")) {
            createThreadAndTurn(exchange, readBody(exchange));
            return;
        }
        if (path.equals("/api/poll") && method.equals("GET")) {
            sendJson(exchange, 200, pollBody(ctx.poller.status()));
            return;
        }
        if (path.equals("/api/poll") && method.equals("POST")) {
            sendJson(exchange, 200, pollBody(ctx.poller.pollNow()));
            return;
        }
        // /api/threads/{id}/...
        if (path.startsWith("/api/threads/")) {
            String[] parts = path.split("/");
            // parts: ["", "api", "threads", "{id}", ...]
            if (parts.length >= 4) {
                String threadId = parts[3];
                String action = parts.length >= 5 ? parts[4] : "";
                AgentThreadRecord thread = ctx.repo.loadThread(threadId);
                if (thread == null) {
                    throw HttpProblem.of("source.not-found", "线程不存在", threadId,
                            "请从待办工单或手工录入发起");
                }
                if (action.equals("turn") && method.equals("POST")) {
                    runTurn(exchange, threadId, readBody(exchange));
                    return;
                }
                if (action.equals("confirm") && method.equals("POST")) {
                    confirm(exchange, threadId, readBody(exchange));
                    return;
                }
                if (action.equals("mode") && method.equals("POST")) {
                    switchMode(exchange, threadId, readBody(exchange));
                    return;
                }
                if (action.equals("submit") && method.equals("POST")) {
                    submit(exchange, threadId, readBody(exchange));
                    return;
                }
                if (action.equals("followup") && method.equals("POST")) {
                    followup(exchange, threadId, readBody(exchange));
                    return;
                }
                if (action.equals("withdraw") && method.equals("POST")) {
                    withdraw(exchange, threadId, readBody(exchange));
                    return;
                }
                if (action.equals("redraft") && method.equals("POST")) {
                    redraft(exchange, threadId, readBody(exchange));
                    return;
                }
                if (action.equals("versions") && method.equals("GET")) {
                    sendJson(exchange, 200, versionsBody(threadId));
                    return;
                }
                if (action.equals("compare") && method.equals("GET")) {
                    compareVersions(exchange, threadId,
                            exchange.getRequestURI().getQuery());
                    return;
                }
                if (action.equals("audit-export") && method.equals("GET")) {
                    auditExport(exchange, threadId, exchange.getRequestURI().getQuery());
                    return;
                }
                if (action.isEmpty() && method.equals("GET")) {
                    sendJson(exchange, 200, threadBody(threadId));
                    return;
                }
            }
        }
        sendJson(exchange, 404, Map.of("error", "未知接口：" + path));
    }

    private Map<String, Object> stateBody() {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("dataSourceMode", ctx.dataSourceMode());
        body.put("busyThreads", new ArrayList<>(ctx.busyThreads));
        body.put("externalCalls", ctx.externalCalls.get());
        List<Map<String, Object>> threads = new ArrayList<>();
        for (AgentThreadRecord t : ctx.repo.listThreads()) {
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("threadId", t.threadId());
            row.put("woNo", t.woNo());
            row.put("assetNo", t.assetNo());
            row.put("status", t.status().name());
            row.put("statusZh", t.status().zh());
            row.put("mode", t.mode().name());
            row.put("modeZh", t.mode().zh());
            row.put("hasDraft", t.draftJson() != null);
            threads.add(row);
        }
        body.put("threads", threads);
        String active = activeThreadId();
        body.put("activeThread", active == null ? null : threadBody(active));
        body.put("poll", pollBody(ctx.poller.status()));
        return body;
    }

    private String activeThreadId() {
        synchronized (ctx.recentThreadOrder) {
            return ctx.recentThreadOrder.isEmpty() ? null
                    : ctx.recentThreadOrder.get(ctx.recentThreadOrder.size() - 1);
        }
    }

    private Map<String, Object> threadBody(String threadId) {
        AgentThreadRecord thread = ctx.repo.loadThread(threadId);
        Map<String, Object> body = new LinkedHashMap<>();
        if (thread == null) {
            body.put("threadId", threadId);
            body.put("missing", true);
            return body;
        }
        body.put("threadId", thread.threadId());
        body.put("woNo", thread.woNo());
        body.put("assetNo", thread.assetNo());
        body.put("status", thread.status().name());
        body.put("statusZh", thread.status().zh());
        body.put("mode", thread.mode().name());
        body.put("modeZh", thread.mode().zh());
        body.put("draft", thread.draftJson() == null ? null
                : readTreeQuiet(thread.draftJson()));
        body.put("confirmations", ctx.confirmationsOf(threadId));
        body.put("busy", ctx.busyThreads.contains(threadId));
        body.put("events", ctx.repo.events(threadId).stream()
                .map(e -> Map.of("seq", e.seq(), "type", e.type(),
                        "payload", e.payload(), "at", e.at()))
                .toList());
        return body;
    }

    private Object readTreeQuiet(String json) {
        try {
            return MAPPER.readValue(json, Map.class);
        } catch (IOException e) {
            return Map.of("parseError", e.getMessage());
        }
    }

    private Map<String, Object> pollBody(WorkOrderPoller.PollStatus status) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("ok", status.ok());
        body.put("orders", status.orders());
        body.put("problemSlug", status.problemSlug());
        body.put("title", status.title());
        body.put("detail", status.detail());
        body.put("hint", status.hint());
        body.put("at", status.at());
        return body;
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> readBody(HttpExchange exchange) throws IOException {
        try (InputStream in = exchange.getRequestBody()) {
            String body = new String(in.readAllBytes(), StandardCharsets.UTF_8);
            if (body.isBlank()) {
                return Map.of();
            }
            return MAPPER.readValue(body, Map.class);
        } catch (IOException e) {
            throw new IllegalArgumentException("请求体不是合法 JSON：" + e.getMessage());
        }
    }

    private void createThreadAndTurn(HttpExchange exchange, Map<String, Object> body)
            throws IOException {
        DemandRequest request = demandFrom(body);
        String warehouse = String.valueOf(body.getOrDefault("warehouse", ""));
        AgentMode mode = modeFrom(body, AgentMode.PLAN);
        String threadId = "TH-" + Long.toString(System.currentTimeMillis(), 36);
        ctx.repo.createThread(threadId, request.woNo(), request.assetNo(), mode);
        ctx.noteThread(threadId);
        ctx.repo.appendEvent(threadId, "THREAD_CREATED",
                "窗口发起：工单 " + request.woNo() + " / 资产 " + request.assetNo());

        ctx.busyThreads.add(threadId);
        try {
            AgentLoop loop = new AgentLoop(ctx.catalog, ctx.repo);
            loop.runTurn(threadId, new TurnContext(request, warehouse));
        } finally {
            ctx.busyThreads.remove(threadId);
        }
        sendJson(exchange, 200, threadBody(threadId));
    }

    private void runTurn(HttpExchange exchange, String threadId, Map<String, Object> body)
            throws IOException {
        DemandRequest request = demandFrom(body);
        String warehouse = String.valueOf(body.getOrDefault("warehouse", ""));
        ctx.busyThreads.add(threadId);
        try {
            AgentLoop loop = new AgentLoop(ctx.catalog, ctx.repo);
            loop.runTurn(threadId, new TurnContext(request, warehouse));
        } finally {
            ctx.busyThreads.remove(threadId);
        }
        sendJson(exchange, 200, threadBody(threadId));
    }

    @SuppressWarnings("unchecked")
    private DemandRequest demandFrom(Map<String, Object> body) {
        Object itemsRaw = body.get("items");
        if (!(itemsRaw instanceof List<?> items) || items.isEmpty()) {
            throw new IllegalArgumentException("需求条目 items 为空：请至少填一个备件料号");
        }
        List<DemandRequest.DemandItem> demandItems = new ArrayList<>();
        for (Object o : items) {
            Map<String, Object> item = (Map<String, Object>) o;
            demandItems.add(new DemandRequest.DemandItem(
                    String.valueOf(item.get("sku")),
                    item.get("qty") == null ? 1 : ((Number) item.get("qty")).intValue()));
        }
        return new DemandRequest(
                String.valueOf(body.getOrDefault("woNo", "")),
                String.valueOf(body.getOrDefault("assetNo", "")),
                String.valueOf(body.getOrDefault("serialNo", "")),
                String.valueOf(body.getOrDefault("model", "")),
                String.valueOf(body.getOrDefault("suffix", "")),
                String.valueOf(body.getOrDefault("faultDate", "")),
                demandItems);
    }

    private AgentMode modeFrom(Map<String, Object> body, AgentMode fallback) {
        Object mode = body.get("mode");
        if (mode == null) {
            return fallback;
        }
        try {
            return AgentMode.valueOf(String.valueOf(mode).toUpperCase());
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException("模式非法：" + mode + "（ASK / PLAN / EDIT）");
        }
    }

    @SuppressWarnings("unchecked")
    private void confirm(HttpExchange exchange, String threadId, Map<String, Object> body)
            throws IOException {
        String sku = String.valueOf(body.getOrDefault("sku", ""));
        if (sku.isBlank() || "null".equals(sku)) {
            throw new IllegalArgumentException("确认缺 sku");
        }
        boolean checked = Boolean.TRUE.equals(body.get("checked"));
        boolean costConfirmed = Boolean.TRUE.equals(body.get("costConfirmed"));
        String operator = String.valueOf(body.getOrDefault("operator", "窗口用户"));
        ctx.recordConfirmation(threadId, new ItemConfirmation(
                sku,
                checked ? ConfirmState.CONFIRMED : ConfirmState.PENDING,
                costConfirmed,
                operator,
                LocalDateTime.now().toString()));
        ctx.repo.appendEvent(threadId, checked ? "ITEM_CONFIRMED" : "ITEM_UNCHECKED",
                operator + " " + (checked ? "确认" : "取消") + " 条目 " + sku
                        + (costConfirmed ? "（含保外成本确认）" : ""));
        sendJson(exchange, 200, threadBody(threadId));
    }

    private void switchMode(HttpExchange exchange, String threadId, Map<String, Object> body)
            throws IOException {
        AgentMode mode = modeFrom(body, AgentMode.PLAN);
        ctx.repo.setMode(threadId, mode);
        ctx.repo.appendEvent(threadId, "MODE_SWITCHED", "切换到「" + mode.zh() + "」模式");
        sendJson(exchange, 200, threadBody(threadId));
    }

    private void submit(HttpExchange exchange, String threadId, Map<String, Object> body)
            throws IOException {
        String operator = String.valueOf(body.getOrDefault("operator", "窗口用户"));
        ctx.busyThreads.add(threadId);
        try {
            AgentLoop loop = new AgentLoop(ctx.catalog, ctx.repo);
            SubmitOutcome outcome = loop.resume(threadId, ctx.confirmationsOf(threadId), operator);
            Map<String, Object> result = new LinkedHashMap<>();
            result.put("submitted", outcome.submitted());
            result.put("receiptNo", outcome.receiptNo());
            result.put("rejectionReason", outcome.rejectionReason());
            result.put("externalCalls", outcome.externalCalls());
            result.put("gate", outcome.gate());
            sendJson(exchange, outcome.submitted() ? 200 : 409, result);
        } finally {
            ctx.busyThreads.remove(threadId);
        }
    }

    /** 撤回草稿（Task 27）：作废当前版本 + 清确认（痕迹在事件账）；外发计数恒 0。 */
    private void withdraw(HttpExchange exchange, String threadId, Map<String, Object> body)
            throws IOException {
        String operator = String.valueOf(body.getOrDefault("operator", "窗口用户"));
        String reason = String.valueOf(body.getOrDefault("reason", ""));
        if ("null".equals(reason)) {
            reason = "";
        }
        AgentLoop loop = new AgentLoop(ctx.catalog, ctx.repo);
        AgentLoop.WithdrawResult r = loop.withdraw(threadId, operator, reason,
                () -> ctx.confirmations.remove(threadId));
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("withdrawn", r.withdrawn());
        out.put("reason", r.reason());
        out.put("invalidatedVersion", r.invalidatedVersion());
        out.put("externalCalls", r.externalCalls());
        sendJson(exchange, r.withdrawn() ? 200 : 409, out);
    }

    /** 重新起草（Task 27）：撤回之后重跑取数与判定，生成新版本。 */
    private void redraft(HttpExchange exchange, String threadId, Map<String, Object> body)
            throws IOException {
        DemandRequest request = demandFrom(body);
        String warehouse = String.valueOf(body.getOrDefault("warehouse", ""));
        String operator = String.valueOf(body.getOrDefault("operator", "窗口用户"));
        ctx.busyThreads.add(threadId);
        try {
            AgentLoop loop = new AgentLoop(ctx.catalog, ctx.repo);
            loop.redraft(threadId, new TurnContext(request, warehouse), operator);
        } finally {
            ctx.busyThreads.remove(threadId);
        }
        sendJson(exchange, 200, threadBody(threadId));
    }

    /** 版本链列表（Task 27）：版本号 + 保存时间 + 是否作废 + 条目摘要。 */
    private Map<String, Object> versionsBody(String threadId) {
        List<Map<String, Object>> versions = new ArrayList<>();
        for (io.hospital.eqparts.audit.ThreadRepository.DraftVersion v
                : ctx.repo.listDraftVersions(threadId)) {
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("version", v.version());
            row.put("savedAt", v.savedAt());
            row.put("invalidated", v.invalidated());
            try {
                DispatchDraft draft = MAPPER.readValue(v.draftJson(), DispatchDraft.class);
                row.put("draftNo", draft.draftNo());
                row.put("total", draft.summary().total());
                row.put("accept", draft.summary().accept());
                row.put("reject", draft.summary().reject());
                row.put("unresolved", draft.summary().unresolved());
            } catch (Exception e) {
                row.put("parseError", e.getMessage());
            }
            versions.add(row);
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("threadId", threadId);
        out.put("versions", versions);
        return out;
    }

    /** 版本对比（Task 27）：?a=1&b=2 → 逐件号差异。 */
    private void compareVersions(HttpExchange exchange, String threadId, String query)
            throws IOException {
        int a = 1, b = 2;
        if (query != null) {
            for (String pair : query.split("&")) {
                String[] kv = pair.split("=", 2);
                if (kv.length == 2) {
                    if (kv[0].equals("a")) {
                        a = Integer.parseInt(kv[1]);
                    } else if (kv[0].equals("b")) {
                        b = Integer.parseInt(kv[1]);
                    }
                }
            }
        }
        AgentLoop loop = new AgentLoop(ctx.catalog, ctx.repo);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("threadId", threadId);
        out.put("versionA", a);
        out.put("versionB", b);
        out.put("diffs", loop.compareVersions(threadId, a, b));
        sendJson(exchange, 200, out);
    }

    private void followup(HttpExchange exchange, String threadId, Map<String, Object> body)
            throws IOException {
        String question = String.valueOf(body.getOrDefault("question", ""));
        if (question.isBlank() || "null".equals(question)) {
            throw new IllegalArgumentException("追问内容为空");
        }
        // Task 25：追问不重复取数 —— 引用第一轮缓存数据回答 + 多轮上下文投影。
        AgentLoop loop = new AgentLoop(ctx.catalog, ctx.repo);
        AgentLoop.FollowUpResult result = loop.followUp(threadId, question, 5, 8000);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("threadId", threadId);
        out.put("question", question);
        out.put("newToolCalls", result.newToolCalls());
        out.put("conclusions", result.conclusions());
        out.put("keptTurns", result.projection().keptTurns());
        out.put("trimLog", result.projection().trimLog());
        out.put("estimatedTokens", result.projection().estimatedTokens());
        sendJson(exchange, 200, out);
    }

    /** 审计包导出（Task 29）：?format=md|json，落 reports/audit/ 并回内容（脱敏自检过才交付）。 */
    private void auditExport(HttpExchange exchange, String threadId, String query)
            throws IOException {
        String format = "md";
        if (query != null) {
            for (String pair : query.split("&")) {
                String[] kv = pair.split("=", 2);
                if (kv.length == 2 && kv[0].equals("format") && kv[1].equals("json")) {
                    format = "json";
                }
            }
        }
        AgentThreadRecord thread = ctx.repo.loadThread(threadId);
        java.util.List<io.hospital.eqparts.audit.AuditPackageExporter.IdemEntry> entries =
                thread.woNo() == null ? java.util.List.of()
                        : ctx.idempotency.byWoNo(thread.woNo()).stream()
                                .map(io.hospital.eqparts.audit.AuditPackageExporter.IdemEntry::from)
                                .toList();
        java.util.List<java.nio.file.Path> paths =
                io.hospital.eqparts.audit.AuditPackageExporter.exportPackage(
                        threadId, java.nio.file.Path.of("reports/audit"), ctx.repo, thread, entries);
        java.nio.file.Path chosen = "json".equals(format) ? paths.get(1) : paths.get(0);
        byte[] bytes = java.nio.file.Files.readString(chosen,
                java.nio.charset.StandardCharsets.UTF_8).getBytes(java.nio.charset.StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type",
                "json".equals(format) ? "application/json; charset=utf-8"
                        : "text/markdown; charset=utf-8");
        exchange.getResponseHeaders().set("Content-Disposition",
                "attachment; filename=\"" + chosen.getFileName() + "\"");
        exchange.sendResponseHeaders(200, bytes.length);
        try (OutputStream os = exchange.getResponseBody()) {
            os.write(bytes);
        }
    }

    private void sendJson(HttpExchange exchange, int code, Object body) throws IOException {
        byte[] bytes = MAPPER.writeValueAsBytes(body);
        exchange.getResponseHeaders().set("Content-Type", "application/json; charset=utf-8");
        exchange.sendResponseHeaders(code, bytes.length);
        try (OutputStream os = exchange.getResponseBody()) {
            os.write(bytes);
        }
    }
}