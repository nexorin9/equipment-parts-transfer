package io.hospital.eqparts.writeback;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.hospital.eqparts.adapters.HttpProblem;
import io.hospital.eqparts.adapters.ProblemSlugs;
import io.hospital.eqparts.audit.IdempotencyStore;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.BiConsumer;

/**
 * ITSM 写回客户端（Task 11）：本项目**唯一改变真实业务状态**的路径。
 *
 * <p>协议（spec.md §2 外发字段规范）：
 * {@code POST {itsm_base_url}/api/v1/work-orders/{wo_no}/dispatch-requests}，
 * 头带 {@code Authorization: Bearer $ITSM_API_TOKEN} +
 * {@code Idempotency-Key: sha256(woNo|sku|batchKey)}；
 * 响应 {@code {receiptNo, acceptedAt, state}}。
 *
 * <p>幂等纪律：
 * <ol>
 *   <li>发出请求**前**先登记幂等键（putIfAbsent）—— 进程在请求途中挂掉，
 *       补发时同键命中，对端只生成一张单；</li>
 *   <li>同键重投：已有回执 → 直接返回同一回执号，**不再外发**；</li>
 *   <li>拿到回执 → complete 回写幂等键表 + 线程账（谁 operator / 何时 / 回执号）。</li>
 * </ol>
 *
 * <p>失败恢复：5xx / 超时 / 连接失败 → 退避重试 ≤ 3 → 仍失败置
 * {@code pending_writeback}（幂等键表保持 PENDING + 线程账留痕 + 托盘提示），
 * 不静默丢弃；401/403 凭据问题不可恢复 → 不重试直接 pending（重试无效，
 * Task 26 的失败分级同口径）。
 *
 * <p>凭据只从环境变量读，不进 URL、不进日志、不进错误详情、不进线程账。
 */
public final class DispatchRequestClient {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final List<String> VALID_STATES = List.of("ACCEPTED", "REJECTED", "PENDING");

    /** 配置（toString 掩码 token）。 */
    public record ClientConfig(
            String itsmBaseUrl,
            String itsmApiToken,
            int timeoutMs,
            int maxRetries) {

        public static ClientConfig fromEnvironment() {
            return fromEnvironment(System.getenv());
        }

        public static ClientConfig fromEnvironment(Map<String, String> env) {
            return new ClientConfig(
                    env.getOrDefault("ITSM_API_BASE_URL", ""),
                    env.getOrDefault("ITSM_API_TOKEN", ""),
                    parseIntOr(env.get("ITSM_TIMEOUT_MS"), 5000),
                    parseIntOr(env.get("ITSM_MAX_RETRIES"), 3));
        }

        @Override
        public String toString() {
            return "ClientConfig[itsmBaseUrl=" + itsmBaseUrl
                    + ", itsmApiToken=***"
                    + ", timeoutMs=" + timeoutMs
                    + ", maxRetries=" + maxRetries + "]";
        }
    }

    /**
     * @param ok               是否拿到回执
     * @param receiptNo        回执号（ok 时非空；同键重投时与首次一致）
     * @param acceptedAt       对端受理时间
     * @param state            对端状态（ACCEPTED / REJECTED / PENDING）
     * @param externalCalls    本次 submit 实际发生的出站 HTTP 次数（重投命中 = 0）
     * @param attempts         含重试的总尝试次数
     * @param latencyMs        最后一次出站耗时
     * @param failureDetail    失败原因（工程师能看懂）
     * @param idempotencyKey   本次使用的幂等键
     * @param pendingWriteback 是否已置 pending_writeback（失败达上限）
     * @param replayed         是否同键命中直接返回（未外发）
     */
    public record SubmitResult(
            boolean ok,
            String receiptNo,
            String acceptedAt,
            String state,
            int externalCalls,
            int attempts,
            long latencyMs,
            String failureDetail,
            String idempotencyKey,
            boolean pendingWriteback,
            boolean replayed) {
    }

    private final ClientConfig config;
    private final HttpClient client;
    private final IdempotencyStore idempotency;
    private final PendingNotifier notifier;
    private final BiConsumer<String, String> eventSink;
    /** 补发队列（Task 39）：失败达上限 → 落队列（含原始请求体）；null = 不入队（旧构造兼容）。 */
    private final PendingWritebackStore pendingStore;

    public DispatchRequestClient(ClientConfig config, IdempotencyStore idempotency) {
        this(config, idempotency, null, PendingNotifier.NOOP, null,
                HttpClient.newBuilder()
                        .connectTimeout(Duration.ofMillis(Math.min(config.timeoutMs(), 5000)))
                        .followRedirects(HttpClient.Redirect.NEVER)
                        .build());
    }

    public DispatchRequestClient(ClientConfig config, IdempotencyStore idempotency,
                                 PendingNotifier notifier, BiConsumer<String, String> eventSink,
                                 HttpClient client) {
        this(config, idempotency, null, notifier, eventSink, client);
    }

    /**
     * @param pendingStore 补发队列（Task 39）；非 null 时失败达上限落队列
     */
    public DispatchRequestClient(ClientConfig config, IdempotencyStore idempotency,
                                 PendingWritebackStore pendingStore,
                                 PendingNotifier notifier, BiConsumer<String, String> eventSink,
                                 HttpClient client) {
        this.config = config;
        this.idempotency = idempotency;
        this.pendingStore = pendingStore;
        this.notifier = notifier == null ? PendingNotifier.NOOP : notifier;
        this.eventSink = eventSink;
        this.client = client;
    }

    /**
     * 递交一张调拨单。
     *
     * @param request  已逐条确认的调拨单（闸门在 AgentLoop.resume，客户端只认已确认的单）
     * @param batchKey 递交批次键（同一张单重投沿用，不换）
     * @param operator 操作人（留痕：谁递交的）
     */
    public SubmitResult submit(DispatchRequest request, String batchKey, String operator) {
        return doSubmit(request, batchKey, operator).base();
    }

    /** doSubmit 的原始产物：单级结果 + 对端响应节点（部分成功拆分用，Task 38）。 */
    private record RawSubmit(SubmitResult base, JsonNode responseNode) {
    }

    /**
     * 部分成功与逐条回执（Task 38）：对端返回 items[] 逐条结果时，拆成
     * 「已成功的一张 + 待重试的一张」；成功条目不重复递交，失败条目可单独重试
     * （重试沿用该条目集的幂等键，同键命中取回同一回执号，不生成第二张单）。
     * 逐条回执经 eventSink 落线程账（ITEM_RECEIPT，与草稿条目绑定）。
     */
    public SplitSubmitResult submitWithSplit(DispatchRequest request, String batchKey,
                                             String operator) {
        RawSubmit raw = doSubmit(request, batchKey, operator);
        List<PartialSubmitCoordinator.ItemReceipt> receipts = List.of();
        DispatchRequest retryPart = null;
        JsonNode node = raw.responseNode();
        if (node != null && node.has("items") && node.get("items").isArray()
                && !node.get("items").isEmpty()) {
            PartialSubmitCoordinator.SplitResult split =
                    PartialSubmitCoordinator.process(request, node,
                            raw.base().receiptNo(), raw.base().acceptedAt());
            receipts = split.receipts();
            retryPart = split.retryPart();
            // 逐条回执落盘：每条含 receiptNo / acceptedAt / 对端明细，与草稿条目绑定。
            for (PartialSubmitCoordinator.ItemReceipt r : receipts) {
                emit("ITEM_RECEIPT", "条目 " + r.sku() + " ×" + r.qty()
                        + (r.accepted()
                                ? " 已受理 · 回执 " + r.receiptNo()
                                        + (r.acceptedAt() == null ? "" : " · " + r.acceptedAt())
                                : " 被拒 · " + r.failureReason()));
            }
        }
        return new SplitSubmitResult(raw.base(), receipts, retryPart);
    }

    /** {@link #submitWithSplit} 的结果：单级结果 + 逐条回执 + 待重试部分。 */
    public record SplitSubmitResult(
            SubmitResult base,
            List<PartialSubmitCoordinator.ItemReceipt> itemReceipts,
            DispatchRequest retryPart) {
    }

    private RawSubmit doSubmit(DispatchRequest request, String batchKey, String operator) {
        requireConfigured();
        String key = IdempotencyKey.generateForDispatch(
                request.woNo(), request.items().stream().map(DispatchRequest.Item::sku).toList(),
                batchKey);

        // 1) 幂等预检：同键已有回执 → 直接返回，不再外发（对端只生成一张单）。
        Optional<IdempotencyStore.Entry> existing = idempotency.find(key);
        if (existing.isPresent() && existing.get().completed()) {
            emit("WRITEBACK_REPLAY",
                    "同键重投命中回执 " + existing.get().receiptNo() + "，未产生外发调用（operator=" + operator + "）");
            return new RawSubmit(new SubmitResult(true, existing.get().receiptNo(), null,
                    existing.get().state(), 0, 0, 0, null, key, false, true), null);
        }

        // 2) 发出请求前登记幂等键（崩溃安全：补发同键命中）。
        idempotency.putIfAbsent(key, request.woNo(),
                String.join(",", request.items().stream().map(DispatchRequest.Item::sku).toList()),
                batchKey);

        // 3) 外发 + 退避重试。
        String url = config.itsmBaseUrl().endsWith("/")
                ? config.itsmBaseUrl() + "api/v1/work-orders/" + request.woNo() + "/dispatch-requests"
                : config.itsmBaseUrl() + "/api/v1/work-orders/" + request.woNo() + "/dispatch-requests";
        String body;
        try {
            body = MAPPER.writeValueAsString(request);
        } catch (IOException e) {
            throw new IllegalStateException("调拨单序列化失败", e);
        }

        int maxAttempts = 1 + Math.max(0, config.maxRetries());
        String lastError = null;
        int attempts = 0;
        long latency = 0;
        for (int attempt = 1; attempt <= maxAttempts; attempt++) {
            attempts = attempt;
            emit("WRITEBACK_CALL", "第 " + attempt + " 次外发 POST /api/v1/work-orders/"
                    + request.woNo() + "/dispatch-requests（Idempotency-Key=" + key.substring(0, 8) + "…）");
            try {
                HttpRequest httpRequest = HttpRequest.newBuilder(URI.create(url))
                        .header("Authorization", "Bearer " + config.itsmApiToken())
                        .header("Content-Type", "application/json; charset=utf-8")
                        .header("Idempotency-Key", key)
                        .timeout(Duration.ofMillis(config.timeoutMs()))
                        .POST(HttpRequest.BodyPublishers.ofString(body, StandardCharsets.UTF_8))
                        .build();
                long t0 = System.nanoTime();
                HttpResponse<String> response = client.send(httpRequest,
                        HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
                latency = (System.nanoTime() - t0) / 1_000_000;
                int status = response.statusCode();

                if (status == 401 || status == 403) {
                    // 凭据问题不可恢复：不重试，直接 pending（错误详情不含 token）。
                    lastError = "ITSM 拒绝访问（" + status + "），凭据可能无效";
                    emit("WRITEBACK_FAILED", lastError);
                    return new RawSubmit(toPending(key, lastError, attempts, latency,
                            externalCalls(attempt), request, batchKey, body), null);
                }
                if (status >= 500 || status == 429 || status == 408) {
                    lastError = "ITSM 服务异常（" + status + "）";
                    emit("WRITEBACK_RETRY", lastError + "，退避重试");
                    sleepBackoff(attempt);
                    continue;
                }
                if (status != 200 && status != 201) {
                    lastError = "ITSM 返回意外状态 " + status;
                    emit("WRITEBACK_FAILED", lastError);
                    return new RawSubmit(toPending(key, lastError, attempts, latency,
                            externalCalls(attempt), request, batchKey, body), null);
                }

                // 200/201：解析响应契约 {receiptNo, acceptedAt, state}。
                JsonNode node;
                try {
                    node = MAPPER.readTree(response.body());
                } catch (IOException e) {
                    lastError = "响应不是合法 JSON：" + e.getMessage();
                    emit("WRITEBACK_FAILED", lastError);
                    return new RawSubmit(toPending(key, lastError, attempts, latency,
                            externalCalls(attempt), request, batchKey, body), null);
                }
                if (!node.hasNonNull("receiptNo")) {
                    lastError = "响应缺 receiptNo（字段规范：receiptNo / acceptedAt / state 三字段齐全）";
                    emit("WRITEBACK_FAILED", lastError);
                    return new RawSubmit(toPending(key, lastError, attempts, latency,
                            externalCalls(attempt), request, batchKey, body), null);
                }
                String receiptNo = node.get("receiptNo").asText();
                String acceptedAt = node.hasNonNull("acceptedAt") ? node.get("acceptedAt").asText() : null;
                String state = node.hasNonNull("state") ? node.get("state").asText() : null;
                if (state != null && !VALID_STATES.contains(state)) {
                    lastError = "响应 state 越界：" + state + "（期望枚举 " + VALID_STATES + "）";
                    emit("WRITEBACK_FAILED", lastError);
                    return new RawSubmit(toPending(key, lastError, attempts, latency,
                            externalCalls(attempt), request, batchKey, body), null);
                }
                // 回执号回写幂等键表 + 线程账。
                idempotency.complete(key, receiptNo, state == null ? "ACCEPTED" : state);
                emit("RECEIPT", "回执号 " + receiptNo + " · operator=" + operator
                        + " · state=" + (state == null ? "ACCEPTED" : state));
                return new RawSubmit(new SubmitResult(true, receiptNo, acceptedAt,
                        state == null ? "ACCEPTED" : state,
                        externalCalls(attempt), attempts, latency, null, key, false, false), node);
            } catch (HttpTimeoutException e) {
                lastError = "外发超时（" + config.timeoutMs() + "ms）";
                emit("WRITEBACK_RETRY", lastError + "，退避重试");
                sleepBackoff(attempt);
            } catch (IOException e) {
                lastError = "连接失败：" + e.getMessage();
                emit("WRITEBACK_RETRY", lastError + "，退避重试");
                sleepBackoff(attempt);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                lastError = "请求被中断";
                emit("WRITEBACK_FAILED", lastError);
                return new RawSubmit(toPending(key, lastError, attempts, latency,
                        externalCalls(attempt), request, batchKey, body), null);
            }
        }
        emit("WRITEBACK_FAILED", "重试 " + attempts + " 次仍失败：" + lastError);
        return new RawSubmit(toPending(key, lastError, attempts, latency,
                externalCalls(attempts), request, batchKey, body), null);
    }

    /**
     * 置 pending_writeback（Task 39）：幂等键表保持 PENDING + 落补发队列
     * （含原始请求体、幂等键、尝试次数、最后错误）+ 托盘提示，不静默丢弃。
     */
    private SubmitResult toPending(String key, String lastError, int attempts, long latency,
                                   int calls, DispatchRequest request, String batchKey,
                                   String bodyJson) {
        int pendingCount = idempotency.pending().size();
        if (pendingStore != null) {
            String now = java.time.LocalDateTime.now()
                    .format(java.time.format.DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss"));
            pendingStore.put(new PendingWritebackStore.PendingEntry(
                    key, request.woNo(),
                    String.join(",", request.items().stream()
                            .map(DispatchRequest.Item::sku).toList()),
                    batchKey, bodyJson, attempts, lastError, now, now));
            pendingCount = Math.max(pendingCount, pendingStore.count());
        }
        notifier.onPendingWriteback(pendingCount, lastError);
        emit("PENDING_WRITEBACK", "写回转入补发队列（当前待补发 " + pendingCount + " 条）：" + lastError);
        return new SubmitResult(false, null, null, null, calls, attempts, latency,
                lastError, key, true, false);
    }

    /** 出站调用计数：本次 submit 实际发出的 HTTP 次数（含重试）。 */
    private int externalCalls(int attemptsMade) {
        return attemptsMade;
    }

    private void requireConfigured() {
        if (config.itsmBaseUrl() == null || config.itsmBaseUrl().isBlank()
                || config.itsmApiToken() == null || config.itsmApiToken().isBlank()) {
            throw HttpProblem.of(ProblemSlugs.SOURCE_UNAUTHORIZED, "ITSM 写回凭据未配置",
                    "ITSM_API_BASE_URL / ITSM_API_TOKEN 至少一个为空",
                    "请信息科把凭据写进环境变量（不要写进代码或配置文件明文）");
        }
    }

    private void emit(String type, String payload) {
        if (eventSink != null) {
            eventSink.accept(type, payload);
        }
    }

    private void sleepBackoff(int attempt) {
        try {
            Thread.sleep(Math.min(50L * (1L << (attempt - 1)), 400));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private static int parseIntOr(String raw, int fallback) {
        if (raw == null || raw.isBlank()) {
            return fallback;
        }
        try {
            return Integer.parseInt(raw.trim());
        } catch (NumberFormatException e) {
            return fallback;
        }
    }

    /** 字段规范文件路径（config/itsm-dispatch-spec.json，Task 37 契约测试比对）。 */
    public static String fieldSpecPath() {
        return "config/itsm-dispatch-spec.json";
    }

    /** 请求体序列化（契约测试与客户端共用同一实现，防止「测试一套、外发一套」）。 */
    public static String serialize(DispatchRequest request) throws IOException {
        return MAPPER.writeValueAsString(request);
    }

    /** 列出所有失败过的幂等键（对账视图用，Task 39）。 */
    public List<IdempotencyStore.Entry> pendingEntries() {
        List<IdempotencyStore.Entry> pending = new ArrayList<>(idempotency.pending());
        return pending;
    }
}