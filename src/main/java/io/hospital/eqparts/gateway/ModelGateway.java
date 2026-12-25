package io.hospital.eqparts.gateway;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/**
 * 单一模型出口（ModelGateway，spec.md §8）：业务层只调这一个类，
 * 不直接耦合任何厂商 SDK。OpenAI-compatible {@code /chat/completions}：
 *
 * <ul>
 *   <li>主通道：{@code tools}（函数调用）—— 参数 schema 取自工具目录
 *       （Task 28 的契约注册表固定 args schema，模型不得自造字段）；</li>
 *   <li>备选通道：{@code response_format=json_object}（结构化 JSON 输出 +
 *       本地 schema 校验）—— 网关不支持 tools 时启用（$MODEL_TOOL_MODE）；</li>
 *   <li>降级：超时 / 连接失败 / 5xx → 退避重试 ≤ $MODEL_MAX_RETRIES（默认 2）→
 *       仍失败返回 {@code degraded=true}，由调用方走确定性通道；
 *       模型不可达时**不推进任何业务状态**；</li>
 *   <li>解析失败 / schema 不符 → 重试一次 → 仍失败同样降级。</li>
 * </ul>
 *
 * <p>凭据只进 Authorization 头，不进 URL、不进日志、不进错误详情。
 */
public final class ModelGateway {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    public record ChatMessage(String role, String content) {
        public static ChatMessage system(String content) {
            return new ChatMessage("system", content);
        }

        public static ChatMessage user(String content) {
            return new ChatMessage("user", content);
        }

        public static ChatMessage assistant(String content) {
            return new ChatMessage("assistant", content);
        }
    }

    /** 工具声明：name + 描述 + 入参 JSON Schema（schema 字符串由工具目录提供）。 */
    public record ToolSpec(String name, String description, String parametersJson) {
    }

    /** 解析出的函数调用。 */
    public record ToolCall(String name, String argumentsJson) {
    }

    /**
     * 一次调用的结果。degraded=true 表示重试耗尽或解析失败，
     * 调用方必须走确定性通道并把语义字段标 unavailable，绝不编造。
     */
    public record ModelCallResult(
            boolean ok,
            String content,
            List<ToolCall> toolCalls,
            int promptTokens,
            int completionTokens,
            long latencyMs,
            String finishReason,
            boolean degraded,
            String failureDetail,
            String traceId,
            int attempts) {
    }

    private final ModelGatewayConfig config;
    private final HttpClient client;
    /** 能力探测落盘钩子（Task 32）：生产接文件写手，测试接内存捕获；null = 不落盘。 */
    private final java.util.function.Consumer<CapabilityProbe> probeSink;
    private CapabilityProbe cachedProbe;

    public ModelGateway(ModelGatewayConfig config) {
        this(config, null);
    }

    public ModelGateway(ModelGatewayConfig config,
                        java.util.function.Consumer<CapabilityProbe> probeSink) {
        this(config, probeSink, HttpClient.newBuilder()
                .connectTimeout(Duration.ofMillis(Math.min(config.timeoutMs(), 5000)))
                .followRedirects(HttpClient.Redirect.NEVER)
                .build());
    }

    ModelGateway(ModelGatewayConfig config,
                 java.util.function.Consumer<CapabilityProbe> probeSink, HttpClient client) {
        this.config = config;
        this.probeSink = probeSink;
        this.client = client;
    }

    public ModelGatewayConfig config() {
        return config;
    }

    /**
     * 能力探测结果（Task 32）：网关是否支持 tools 通道 + 当前模式 + 依据。
     * 首次调用探测一次并记忆；显式 $MODEL_TOOL_MODE=tools/json 时按配置记录、不探测。
     */
    public record CapabilityProbe(
            boolean toolsSupported,
            String mode,
            String detail,
            String traceId) {
    }

    /**
     * 能力探测：$MODEL_TOOL_MODE 控制（tools / json / auto）。
     * auto → 发最小探测请求：正常应答 → tools 可用；应答结构不符/400 → tools 不可用
     * → 切 json 通道；端点不可达 → 两通道都降级（调用方走确定性通道，不推进业务状态）。
     * 探测结果经 probeSink 落盘（生产：reports/model-capability-probe.json）。
     */
    public synchronized CapabilityProbe probeCapability() {
        if (cachedProbe != null) {
            return cachedProbe;
        }
        String mode = config.toolMode();
        CapabilityProbe probe;
        if ("tools".equals(mode)) {
            probe = new CapabilityProbe(true, "configured-tools",
                    "$MODEL_TOOL_MODE 显式指定 tools 通道（跳过探测）", null);
        } else if ("json".equals(mode)) {
            probe = new CapabilityProbe(false, "configured-json",
                    "$MODEL_TOOL_MODE 显式指定 json 通道（跳过探测）", null);
        } else {
            ModelCallResult r = chat(
                    List.of(ChatMessage.user("ping")),
                    List.of(new ToolSpec("probe_tool", "能力探测用空工具",
                            "{\"type\":\"object\",\"properties\":{}}")),
                    null);
            if (r.ok()) {
                probe = new CapabilityProbe(true, "tools",
                        "探测成功：网关正常应答（可承载 tool_calls）", r.traceId());
            } else {
                probe = new CapabilityProbe(false, "json",
                        "探测未成功（" + r.failureDetail() + "），切 json 通道；"
                                + "若 json 仍失败走确定性降级", r.traceId());
            }
        }
        cachedProbe = probe;
        if (probeSink != null) {
            probeSink.accept(probe);
        }
        return probe;
    }

    /** 已记忆的能力探测（未探测过返回 null）。 */
    public synchronized CapabilityProbe cachedProbe() {
        return cachedProbe;
    }

    /**
     * 探测结果落盘（Task 32）：JSON 格式写 file（生产接 reports/model-capability-probe.json，
     * 测试可接临时目录）。落盘内容不含凭据。
     */
    public static void writeProbeToFile(CapabilityProbe probe, java.nio.file.Path file)
            throws IOException {
        if (file.toAbsolutePath().getParent() != null) {
            Files.createDirectories(file.toAbsolutePath().getParent());
        }
        ObjectNode node = MAPPER.createObjectNode();
        node.put("toolsSupported", probe.toolsSupported());
        node.put("mode", probe.mode());
        node.put("detail", probe.detail());
        node.put("traceId", probe.traceId() == null ? "" : probe.traceId());
        node.put("probedAt", java.time.LocalDateTime.now().toString());
        Files.writeString(file, MAPPER.writerWithDefaultPrettyPrinter().writeValueAsString(node),
                StandardCharsets.UTF_8);
    }

    /**
     * 发起一次 chat/completions 调用。
     *
     * @param tools          函数调用工具声明（null/空 = 走 JSON 通道）
     * @param jsonSchemaHint JSON 通道的输出约束提示（写进 system 消息）
     */
    public ModelCallResult chat(List<ChatMessage> messages, List<ToolSpec> tools, String jsonSchemaHint) {
        return chat(messages, tools, jsonSchemaHint, null);
    }

    /**
     * 带载荷校验器的调用：tools 通道校验工具 arguments、json 通道校验 content。
     * 校验不过 = 解析失败 → 重试一次 → 仍失败降级（spec.md §8）。
     */
    public ModelCallResult chat(List<ChatMessage> messages, List<ToolSpec> tools,
                                String jsonSchemaHint,
                                java.util.function.Predicate<String> payloadValidator) {
        String traceId = UUID.randomUUID().toString();
        if (!config.configured()) {
            return new ModelCallResult(false, null, List.of(), 0, 0, 0, "not_configured",
                    true, "模型未配置（MODEL_BASE_URL / MODEL_API_KEY / MODEL_NAME 缺失）",
                    traceId, 0);
        }

        ObjectNode body = MAPPER.createObjectNode();
        body.put("model", config.model());
        ArrayNode msgArray = body.putArray("messages");
        for (ChatMessage m : messages) {
            ObjectNode node = msgArray.addObject();
            node.put("role", m.role());
            node.put("content", m.content());
        }
        boolean useTools = tools != null && !tools.isEmpty() && !"json".equals(config.toolMode());
        if (useTools) {
            ArrayNode toolArray = body.putArray("tools");
            for (ToolSpec spec : tools) {
                ObjectNode tool = toolArray.addObject();
                tool.put("type", "function");
                ObjectNode fn = tool.putObject("function");
                fn.put("name", spec.name());
                fn.put("description", spec.description());
                fn.set("parameters", parseSchemaOrNull(spec.parametersJson()));
            }
            body.put("tool_choice", "auto");
        } else if (jsonSchemaHint != null && !jsonSchemaHint.isBlank()) {
            ObjectNode format = body.putObject("response_format");
            format.put("type", "json_object");
        }

        String url = config.baseUrl().endsWith("/")
                ? config.baseUrl() + "chat/completions"
                : config.baseUrl() + "/chat/completions";

        int maxAttempts = 1 + Math.max(0, config.maxRetries());
        String lastFailure = null;
        long started = System.nanoTime();
        for (int attempt = 1; attempt <= maxAttempts; attempt++) {
            try {
                HttpRequest request = HttpRequest.newBuilder(URI.create(url))
                        .header("Authorization", "Bearer " + config.apiKey())
                        .header("Content-Type", "application/json")
                        .timeout(Duration.ofMillis(config.timeoutMs()))
                        .POST(HttpRequest.BodyPublishers.ofString(
                                MAPPER.writeValueAsString(body), StandardCharsets.UTF_8))
                        .build();
                HttpResponse<String> response = client.send(request,
                        HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
                long latency = (System.nanoTime() - started) / 1_000_000;

                int status = response.statusCode();
                if (status == 401 || status == 403) {
                    // 凭据问题不可恢复：不重试，直接降级（错误详情不含 key）。
                    return degraded(traceId, attempt, latency,
                            "模型网关拒绝访问（" + status + "），凭据可能无效");
                }
                if (status >= 500 || status == 429) {
                    lastFailure = "网关异常（" + status + "）";
                    sleepBackoff(attempt);
                    continue;
                }
                if (status != 200) {
                    return degraded(traceId, attempt, latency, "网关返回意外状态 " + status);
                }

                Parsed parsed = parseResponse(response.body(), useTools);
                if (parsed == null) {
                    // 解析失败 / schema 不符：重试一次（第 2 次仍失败即降级）。
                    lastFailure = "响应解析失败或结构不符";
                    if (attempt >= 2) {
                        return degraded(traceId, attempt, latency, lastFailure);
                    }
                    continue;
                }
                if (payloadValidator != null && !payloadValidator.test(extractPayload(parsed, useTools))) {
                    lastFailure = "响应载荷未通过 schema 校验";
                    if (attempt >= 2) {
                        return degraded(traceId, attempt, latency, lastFailure);
                    }
                    continue;
                }
                return new ModelCallResult(true, parsed.content(), parsed.toolCalls(),
                        parsed.promptTokens, parsed.completionTokens, latency,
                        parsed.finishReason, false, null, traceId, attempt);
            } catch (HttpTimeoutException e) {
                lastFailure = "超时（" + config.timeoutMs() + "ms）";
                sleepBackoff(attempt);
            } catch (IOException e) {
                lastFailure = "连接失败：" + e.getMessage();
                sleepBackoff(attempt);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return degraded(traceId, attempt, 0, "请求被中断");
            } catch (RuntimeException e) {
                lastFailure = e.getMessage();
                sleepBackoff(attempt);
            }
        }
        long latency = (System.nanoTime() - started) / 1_000_000;
        return degraded(traceId, maxAttempts, latency,
                "重试 " + maxAttempts + " 次仍失败：" + lastFailure);
    }

    private ModelCallResult degraded(String traceId, int attempts, long latencyMs, String detail) {
        return new ModelCallResult(false, null, List.of(), 0, 0, latencyMs,
                "degraded", true, detail, traceId, attempts);
    }

    private void sleepBackoff(int attempt) {
        try {
            Thread.sleep(Math.min(100L * (1L << (attempt - 1)), 800));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private record Parsed(String content, List<ToolCall> toolCalls,
                          int promptTokens, int completionTokens, String finishReason) {
    }

    /** 取待校验载荷：tools 通道取第一个工具调用的 arguments，json 通道取 content。 */
    private static String extractPayload(Parsed parsed, boolean useTools) {
        if (useTools && !parsed.toolCalls().isEmpty()) {
            return parsed.toolCalls().get(0).argumentsJson();
        }
        return parsed.content() == null ? "" : parsed.content();
    }

    /** 解析 OpenAI-compatible 响应；结构不符返回 null（触发重试/降级）。 */
    private Parsed parseResponse(String body, boolean useTools) {
        try {
            JsonNode root = MAPPER.readTree(body);
            JsonNode choices = root.get("choices");
            if (choices == null || !choices.isArray() || choices.isEmpty()) {
                return null;
            }
            JsonNode message = choices.get(0).get("message");
            if (message == null) {
                return null;
            }
            String content = message.hasNonNull("content") ? message.get("content").asText() : null;
            List<ToolCall> toolCalls = new ArrayList<>();
            JsonNode calls = message.get("tool_calls");
            if (calls != null && calls.isArray()) {
                for (JsonNode call : calls) {
                    JsonNode fn = call.get("function");
                    if (fn == null || !fn.hasNonNull("name")) {
                        return null;
                    }
                    toolCalls.add(new ToolCall(fn.get("name").asText(),
                            fn.hasNonNull("arguments") ? fn.get("arguments").asText() : "{}"));
                }
            }
            if (useTools && toolCalls.isEmpty() && (content == null || content.isBlank())) {
                return null; // tools 通道既无工具调用也无内容 = 结构不符
            }
            if (!useTools && (content == null || content.isBlank())) {
                return null;
            }
            JsonNode usage = root.get("usage");
            int promptTokens = usage != null && usage.hasNonNull("prompt_tokens")
                    ? usage.get("prompt_tokens").asInt() : 0;
            int completionTokens = usage != null && usage.hasNonNull("completion_tokens")
                    ? usage.get("completion_tokens").asInt() : 0;
            String finishReason = choices.get(0).hasNonNull("finish_reason")
                    ? choices.get(0).get("finish_reason").asText() : "stop";
            return new Parsed(content, toolCalls, promptTokens, completionTokens, finishReason);
        } catch (IOException e) {
            return null;
        }
    }

    private JsonNode parseSchemaOrNull(String parametersJson) {
        if (parametersJson == null || parametersJson.isBlank()) {
            return MAPPER.createObjectNode();
        }
        try {
            return MAPPER.readTree(parametersJson);
        } catch (IOException e) {
            return MAPPER.createObjectNode();
        }
    }
}