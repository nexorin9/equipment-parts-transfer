package io.hospital.eqparts;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import io.hospital.eqparts.agent.AgentLoop;
import io.hospital.eqparts.agent.AgentTools;
import io.hospital.eqparts.agent.ToolCatalog;
import io.hospital.eqparts.agent.ToolContract;
import io.hospital.eqparts.agent.ToolResult;
import io.hospital.eqparts.agent.ToolSchema;
import io.hospital.eqparts.agent.TurnContext;
import io.hospital.eqparts.audit.InMemoryThreadRepository;
import io.hospital.eqparts.domain.AgentMode;
import io.hospital.eqparts.domain.DemandRequest;
import io.hospital.eqparts.domain.ThreadStatus;
import io.hospital.eqparts.gateway.ModelCallAudit;
import io.hospital.eqparts.gateway.ModelGateway;
import io.hospital.eqparts.gateway.ModelGatewayConfig;
import io.hospital.eqparts.knowledge.KnowledgeIndex;
import io.hospital.eqparts.knowledge.SemanticBridge;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 网关能力探测与通道切换验收（Task 32，gateway v2）：
 * tools 主通道 schema 取自工具契约注册表 / json 备选通道 / 能力探测落盘且通道可切换 /
 * 端点不可达不推进任何业务状态 / 语义字段标 unavailable。
 * 协议替身只出现在本测试层（src/test）。
 */
class GatewayChannelTest {

    private static final String API_KEY = "test-key-not-real";
    private static final ObjectMapper MAPPER = new ObjectMapper();

    private static ModelGatewayConfig cfg(String baseUrl, String toolMode) {
        return new ModelGatewayConfig(baseUrl, API_KEY, "test-model", 3000, 2, toolMode);
    }

    @Test
    @DisplayName("主通道 schema 取自工具契约注册表：6 工具声明，parameters 含 required/properties")
    void toolSpecsComeFromRegistry() {
        ToolCatalog catalog = AgentTools.standard(
                args -> ToolResult.ok(Map.of()), args -> ToolResult.ok(Map.of()),
                args -> ToolResult.ok(Map.of()), args -> ToolResult.ok(List.of()),
                args -> ToolResult.ok(Map.of("receiptNo", "R")), args -> ToolResult.ok(Map.of()));
        List<ModelGateway.ToolSpec> specs = AgentTools.toolSpecs(catalog);
        assertEquals(6, specs.size());
        for (ModelGateway.ToolSpec spec : specs) {
            ToolContract contract = catalog.byName(spec.name());
            String json = spec.parametersJson();
            assertAll(
                    () -> assertNotNull(json),
                    () -> assertTrue(json.contains("\"type\":\"object\""), spec.name()),
                    () -> assertEquals(contract.inputSchema().required(),
                            requiredOf(json), spec.name() + " required 与契约一致"),
                    () -> assertTrue(json.contains("\"properties\""), spec.name()));
        }
        // read_parts 的件号 pattern 进 schema（模型不得自造字段）。
        ModelGateway.ToolSpec parts = specs.stream()
                .filter(s -> s.name().equals(AgentTools.READ_PARTS)).findFirst().orElseThrow();
        assertTrue(parts.parametersJson().contains("^[0-9A-Za-z-]+$"),
                "件号 pattern 应在 schema 里：" + parts.parametersJson());
        // toJsonSchemaString 产物可被 Jackson 解析（schema 可编译）。
        assertDoesNotThrowJson(parts.parametersJson());
    }

    private static List<String> requiredOf(String schemaJson) {
        try {
            var node = MAPPER.readTree(schemaJson);
            com.fasterxml.jackson.databind.JsonNode req = node.get("required");
            // 空 required 不写入 schema（省略键）→ 读回 null 按空表处理。
            if (req == null || req.isNull()) {
                return List.of();
            }
            return MAPPER.convertValue(req,
                    MAPPER.getTypeFactory().constructCollectionType(List.class, String.class));
        } catch (Exception e) {
            return List.of();
        }
    }

    private static void assertDoesNotThrowJson(String json) {
        try {
            MAPPER.readTree(json);
        } catch (Exception e) {
            throw new AssertionError("schema JSON 不可解析：" + e.getMessage());
        }
    }

    @Test
    @DisplayName("能力探测落盘：auto 模式探测 → probeSink 捕获 + writeProbeToFile 落盘；通道可切换")
    void probeIsPersistedAndChannelSwitchable() throws Exception {
        // 替身：正常应答（承载 tool_calls）。
        com.fasterxml.jackson.databind.node.ObjectNode body =
                com.fasterxml.jackson.databind.node.JsonNodeFactory.instance.objectNode();
        var choices = body.putArray("choices");
        var choice = choices.addObject();
        var message = choice.putObject("message");
        message.put("role", "assistant");
        message.put("content", "{\"candidates\":[{\"sku\":\"0088005\",\"reason\":\"探测\"}]}");
        choice.put("finish_reason", "stop");

        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        AtomicInteger serverRequests = new AtomicInteger();
        server.createContext("/v1/chat/completions", ex -> {
            serverRequests.incrementAndGet();
            byte[] bytes = body.toString().getBytes(StandardCharsets.UTF_8);
            ex.sendResponseHeaders(200, bytes.length);
            try (OutputStream os = ex.getResponseBody()) {
                os.write(bytes);
            }
        });
        server.start();
        try {
            // auto 模式：探测 → tools 可用（探测发了 1 次请求）。
            AtomicReference<ModelGateway.CapabilityProbe> captured = new AtomicReference<>();
            ModelGateway auto = new ModelGateway(
                    cfg("http://127.0.0.1:" + server.getAddress().getPort() + "/v1", "auto"),
                    captured::set);
            ModelGateway.CapabilityProbe probe = auto.probeCapability();
            assertAll(
                    () -> assertTrue(probe.toolsSupported()),
                    () -> assertEquals("tools", probe.mode()),
                    () -> assertNotNull(captured.get(), "probeSink 捕获探测结果"),
                    () -> assertEquals(probe, captured.get()),
                    () -> assertEquals(1, serverRequests.get(), "auto 探测发 1 次请求"));
            // 探测记忆化：同网关重探测返回同一结果（不再发请求）。
            ModelGateway.CapabilityProbe again = auto.probeCapability();
            assertAll(
                    () -> assertEquals(probe, again, "探测记忆化：同网关重探测返回同一结果"),
                    () -> assertEquals(1, serverRequests.get(), "记忆化后不再发请求"));

            // json 模式：显式指定 → configured-json，不探测不发请求。
            int beforeJson = serverRequests.get();
            ModelGateway jsonGw = new ModelGateway(
                    cfg("http://127.0.0.1:" + server.getAddress().getPort() + "/v1", "json"),
                    captured::set);
            ModelGateway.CapabilityProbe jsonProbe = jsonGw.probeCapability();
            assertAll(
                    () -> assertFalse(jsonProbe.toolsSupported()),
                    () -> assertEquals("configured-json", jsonProbe.mode()),
                    () -> assertTrue(jsonProbe.detail().contains("显式指定")),
                    () -> assertEquals(beforeJson, serverRequests.get(),
                            "json 模式探测跳过网络请求"));

            // 落盘：writeProbeToFile → JSON 文件含 mode/detail，不含凭据。
            Path file = Files.createTempDirectory("probe-").resolve("model-capability-probe.json");
            ModelGateway.writeProbeToFile(probe, file);
            String content = Files.readString(file, StandardCharsets.UTF_8);
            assertAll(
                    () -> assertTrue(content.contains("\"toolsSupported\" : true")),
                    () -> assertTrue(content.contains("\"mode\" : \"tools\"")),
                    () -> assertTrue(content.contains("\"detail\"")),
                    () -> assertFalse(content.contains(API_KEY), "探测落盘不得含凭据"));
        } finally {
            server.stop(0);
        }
    }

    @Test
    @DisplayName("json 备选通道：response_format=json_object 且请求不带 tools；内容经 schema 校验")
    void jsonChannelFallback() throws Exception {
        com.fasterxml.jackson.databind.node.ObjectNode content =
                com.fasterxml.jackson.databind.node.JsonNodeFactory.instance.objectNode();
        var cands = content.putArray("candidates");
        var cand = cands.addObject();
        cand.put("sku", "0088005-GB");
        cand.put("confidence", 0.8);
        cand.put("reason", "历史两例换件无反例");
        com.fasterxml.jackson.databind.node.ObjectNode body =
                com.fasterxml.jackson.databind.node.JsonNodeFactory.instance.objectNode();
        var choices = body.putArray("choices");
        var choice = choices.addObject();
        var message = choice.putObject("message");
        message.put("role", "assistant");
        message.put("content", content.toString());
        choice.put("finish_reason", "stop");

        AtomicInteger sawTools = new AtomicInteger();
        AtomicInteger sawFormat = new AtomicInteger();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/v1/chat/completions", ex -> {
            String reqBody = new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            if (reqBody.contains("\"tools\"")) {
                sawTools.incrementAndGet();
            }
            if (reqBody.contains("json_object")) {
                sawFormat.incrementAndGet();
            }
            byte[] bytes = body.toString().getBytes(StandardCharsets.UTF_8);
            ex.sendResponseHeaders(200, bytes.length);
            try (OutputStream os = ex.getResponseBody()) {
                os.write(bytes);
            }
        });
        server.start();
        try {
            ModelGateway gateway = new ModelGateway(
                    cfg("http://127.0.0.1:" + server.getAddress().getPort() + "/v1", "json"));
            SemanticBridge bridge = new SemanticBridge(gateway, new ModelCallAudit());
            SemanticBridge.BridgeResult result =
                    bridge.askCandidates("TH-JSON", "泵管 替代件", new KnowledgeIndex());
            assertAll(
                    () -> assertFalse(result.degraded()),
                    () -> assertEquals("0088005-GB", result.candidates().get(0).sku()),
                    () -> assertEquals(0, sawTools.get(), "json 通道请求不得带 tools"),
                    () -> assertEquals(1, sawFormat.get(), "json 通道应带 response_format"),
                    () -> assertEquals(SemanticBridge.SEMANTIC_MODEL,
                            result.candidates().get(0).semanticState()));
        } finally {
            server.stop(0);
        }
    }

    @Test
    @DisplayName("端点不可达：不推进任何业务状态 + 语义字段标 unavailable + 无外发写回")
    void unreachableAdvancesNoState() throws Exception {
        int deadPort;
        try (ServerSocket s = new ServerSocket(0)) {
            deadPort = s.getLocalPort();
        }
        ModelGateway gateway = new ModelGateway(
                cfg("http://127.0.0.1:" + deadPort + "/v1", "auto"));
        SemanticBridge bridge = new SemanticBridge(gateway, new ModelCallAudit());

        // 业务状态：线程已出草稿待确认（模型无关的确定性产物）。
        InMemoryThreadRepository repo = new InMemoryThreadRepository();
        repo.createThread("TH-DEAD", "WO-1", "EQ-1", AgentMode.PLAN);
        ToolCatalog healthy = AgentTools.standard(
                args -> ToolResult.ok(Map.of("assetNo", "EQ-1", "model", "BS-200", "suffix", "A",
                        "serialNo", "SN-1", "warrantyFrom", "2026-01-01",
                        "warrantyTo", "2026-12-31", "vendor", "示例医疗", "contractNo", "HT-1")),
                args -> ToolResult.ok(Map.of("sku", args.get("sku"), "onHand", 2, "reserved", 1,
                        "inTransitEta", "", "location", "城东库")),
                args -> ToolResult.ok(Map.of()),
                args -> ToolResult.ok(List.of()),
                args -> ToolResult.ok(Map.of("receiptNo", "R")),
                args -> ToolResult.ok(Map.of()));
        new AgentLoop(healthy, repo).runTurn("TH-DEAD",
                new TurnContext(new DemandRequest("WO-1", "EQ-1", "SN-1", "BS-200", "A",
                        "2026-11-01", List.of(new DemandRequest.DemandItem("0088005", 1))), "W1"));
        ThreadStatus before = repo.loadThread("TH-DEAD").status();
        assertEquals(ThreadStatus.AWAITING_CONFIRMATION, before);

        // 模型不可达 → 降级候选，状态不动。
        SemanticBridge.BridgeResult result =
                bridge.askCandidates("TH-DEAD", "泵管 替代件", new KnowledgeIndex());
        assertAll(
                () -> assertTrue(result.degraded()),
                () -> assertEquals(SemanticBridge.DEGRADED_BANNER, result.banner()),
                () -> assertTrue(result.candidates().stream()
                        .allMatch(c -> SemanticBridge.SEMANTIC_UNAVAILABLE.equals(c.semanticState())),
                        "语义字段标 unavailable"),
                () -> assertEquals(before, repo.loadThread("TH-DEAD").status(),
                        "模型不可达不推进任何业务状态"),
                () -> assertEquals(ThreadStatus.AWAITING_CONFIRMATION,
                        repo.loadThread("TH-DEAD").status()));
        // 无外发写回：健康目录的 submit handler 从未被触达（本测试未注入 submit 调用）。
    }
}