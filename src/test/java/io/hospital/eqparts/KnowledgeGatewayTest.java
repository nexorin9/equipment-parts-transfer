package io.hospital.eqparts;

import com.sun.net.httpserver.HttpServer;
import io.hospital.eqparts.domain.Conclusion;
import io.hospital.eqparts.domain.ReasonCode;
import io.hospital.eqparts.domain.SourceRef;
import io.hospital.eqparts.domain.Verdict;
import io.hospital.eqparts.gateway.ModelCallAudit;
import io.hospital.eqparts.gateway.ModelGateway;
import io.hospital.eqparts.gateway.ModelGatewayConfig;
import io.hospital.eqparts.knowledge.CandidateArbitrator;
import io.hospital.eqparts.knowledge.DocumentSegment;
import io.hospital.eqparts.knowledge.EvidenceProjector;
import io.hospital.eqparts.knowledge.KnowledgeIndex;
import io.hospital.eqparts.knowledge.SemanticBridge;
import io.hospital.eqparts.knowledge.SourceType;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 检索域 + 单一模型出口验收（Task 10）：
 * 协议兼容三条（tool-call / 结构化 JSON / 不可达降级）、schema 不符重试一次、
 * 引用回核丢弃、审计字段齐全且无 key 明文、候选仲裁确定性优先。
 */
class KnowledgeGatewayTest {

    private static final String API_KEY = "sk-LOCAL-TEST-KEY-DO-NOT-LEAK";

    // ------------------------------------------------------------------
    // 检索域
    // ------------------------------------------------------------------

    private static KnowledgeIndex sampleIndex() {
        KnowledgeIndex index = new KnowledgeIndex();
        index.add(new DocumentSegment(SourceType.DEVICE_PROFILE, "device-profile.txt",
                "EQ-EXAMPLE-001", 1, 3,
                "生化分析仪 BS-200 后缀 A，序列号 SN-EXAMPLE-001，存放于城东库·龘区·靐号架"));
        index.add(new DocumentSegment(SourceType.VENDOR_MANUAL, "manual.txt",
                "第 3 章 泵管更换", 10, 14,
                "泵管备件 0088005 与国产替代件 0088005-GB 在 BS-200 A 版上厂商声明兼容"));
        index.add(new DocumentSegment(SourceType.ALTERNATIVE_LIST, "alt-list.txt",
                "第 12 行", 12, 12,
                "替代件 0088005-GB 适用于 BS-200 后缀 A；2024 年起两例实际换件无反例"));
        index.add(new DocumentSegment(SourceType.HISTORY_ORDER, "history.txt",
                "WO-EXAMPLE-051", 5, 8,
                "工单 WO-EXAMPLE-051 结案：实际更换件号 0088005-GB，取料库位 城南库·B区·3号架"));
        index.add(new DocumentSegment(SourceType.WARRANTY_CLAUSE, "warranty.txt",
                "条款 4.2", 20, 22,
                "整机保修 12 个月，泵管属保内部件；保外更换需科室二次确认"));
        return index;
    }

    @Test
    @DisplayName("检索域：五类来源命中带行号出处；GB18030 生僻字与超长段落保真")
    void indexSearchesWithLineAnchors() {
        KnowledgeIndex index = sampleIndex();
        assertEquals(5, index.size());
        assertEquals(1, index.byType(SourceType.WARRANTY_CLAUSE).size());

        List<KnowledgeIndex.SearchHit> hits = index.search("泵管 替代件 0088005", 5);
        assertFalse(hits.isEmpty(), "应命中替代件相关段落");
        assertTrue(hits.stream().allMatch(h -> h.segment().lineStart() > 0),
                "命中必须带行号定位");
        // 确定性排序：同输入同序。
        assertEquals(hits.stream().map(h -> h.segment().locator()).toList(),
                index.search("泵管 替代件 0088005", 5).stream()
                        .map(h -> h.segment().locator()).toList());

        // 生僻字与超长段落保真。
        DocumentSegment rare = index.byType(SourceType.DEVICE_PROFILE).get(0);
        assertTrue(rare.text().contains("龘") && rare.text().contains("靐"));
        String longText = "超长段落保真校验".repeat(200); // 1600 字
        DocumentSegment longSeg = new DocumentSegment(SourceType.VENDOR_MANUAL,
                "long.txt", "附录", 1, 90, longText);
        KnowledgeIndex idx2 = new KnowledgeIndex();
        idx2.add(longSeg);
        assertEquals(longText.length(), idx2.byType(SourceType.VENDOR_MANUAL).get(0).text().length(),
                "超长段落不得被截断");
    }

    @Test
    @DisplayName("出处投影：回指得到的留下，回指不上的丢弃并点名「出处不可核」")
    void projectorDiscardsUnverifiableRefs() {
        KnowledgeIndex index = sampleIndex();
        SourceRef good = new SourceRef("manual.txt", "第 3 章 泵管更换", 12, "原文片段", "厂商声明兼容");
        SourceRef badLine = new SourceRef("manual.txt", null, 999, "原文片段", "厂商声明兼容");
        SourceRef badFile = new SourceRef("不存在的文件.txt", null, 1, "原文片段", "x");

        EvidenceProjector.ProjectionResult r =
                EvidenceProjector.project(List.of(good, badLine, badFile), index);
        assertAll(
                () -> assertEquals(1, r.verified().size()),
                () -> assertEquals(2, r.discarded().size()),
                () -> assertFalse(r.allVerified()),
                () -> assertTrue(EvidenceProjector.unverifiableNote(r.discarded()).contains("出处不可核")));
        assertTrue(index.contains(good), "行号落段内 + 原值被包含 = 可回核");
    }

    // ------------------------------------------------------------------
    // 模型网关协议兼容（本地 OpenAI-compatible 替身，只在测试层）
    // ------------------------------------------------------------------

    private static void respond(com.sun.net.httpserver.HttpExchange ex,
                                int code, String body) throws java.io.IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        ex.getResponseHeaders().set("Content-Type", "application/json");
        ex.sendResponseHeaders(code, bytes.length);
        try (OutputStream os = ex.getResponseBody()) {
            os.write(bytes);
        }
    }

    private static ModelGatewayConfig configFor(String baseUrl) {
        return new ModelGatewayConfig(baseUrl, API_KEY, "test-model", 3000, 2, "auto");
    }

    @Test
    @DisplayName("协议兼容 1/3：tools 通道 —— 函数调用响应解析为候选，引用回核通过")
    void toolsChannelProtocol() throws Exception {
        AtomicInteger requests = new AtomicInteger();
        // 替身响应用 Jackson 构造，避免手写转义漂移。
        com.fasterxml.jackson.databind.node.ObjectNode arguments =
                com.fasterxml.jackson.databind.node.JsonNodeFactory.instance.objectNode();
        com.fasterxml.jackson.databind.node.ArrayNode cands = arguments.putArray("candidates");
        com.fasterxml.jackson.databind.node.ObjectNode cand = cands.addObject();
        cand.put("sku", "0088005-GB");
        cand.put("confidence", 0.9);
        cand.put("reason", "厂商声明兼容");
        com.fasterxml.jackson.databind.node.ArrayNode refs = cand.putArray("evidenceRefs");
        com.fasterxml.jackson.databind.node.ObjectNode ref = refs.addObject();
        ref.put("sourceFile", "manual.txt");
        ref.put("row", 12);
        ref.put("field", "原文片段");
        ref.put("rawValue", "厂商声明兼容");

        com.fasterxml.jackson.databind.node.ObjectNode body =
                com.fasterxml.jackson.databind.node.JsonNodeFactory.instance.objectNode();
        com.fasterxml.jackson.databind.node.ArrayNode choices = body.putArray("choices");
        com.fasterxml.jackson.databind.node.ObjectNode choice = choices.addObject();
        com.fasterxml.jackson.databind.node.ObjectNode message = choice.putObject("message");
        message.put("role", "assistant");
        com.fasterxml.jackson.databind.node.ArrayNode calls = message.putArray("tool_calls");
        com.fasterxml.jackson.databind.node.ObjectNode call = calls.addObject();
        call.put("id", "call_1");
        com.fasterxml.jackson.databind.node.ObjectNode fn = call.putObject("function");
        fn.put("name", "suggest_alternatives");
        fn.put("arguments", arguments.toString());
        choice.put("finish_reason", "tool_calls");
        com.fasterxml.jackson.databind.node.ObjectNode usage = body.putObject("usage");
        usage.put("prompt_tokens", 120);
        usage.put("completion_tokens", 45);

        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/v1/chat/completions", ex -> {
            requests.incrementAndGet();
            String auth = ex.getRequestHeaders().getFirst("Authorization");
            assertEquals("Bearer " + API_KEY, auth);
            String reqBody = new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            assertTrue(reqBody.contains("\"tools\""), "tools 通道请求应带 tools 声明");
            respond(ex, 200, body.toString());
        });
        server.start();
        try {
            ModelGateway gateway = new ModelGateway(configFor(
                    "http://127.0.0.1:" + server.getAddress().getPort() + "/v1"));
            ModelCallAudit audit = new ModelCallAudit();
            SemanticBridge bridge = new SemanticBridge(gateway, audit);

            SemanticBridge.BridgeResult result =
                    bridge.askCandidates("TH-1", "泵管 替代件 0088005", sampleIndex());
            assertAll(
                    // Task 32：auto 模式首次调用先做能力探测（1 次）+ 主调用（1 次）= 2 次请求。
                    () -> assertEquals(2, requests.get()),
                    () -> assertFalse(result.degraded()),
                    () -> assertEquals(1, result.candidates().size()),
                    () -> assertEquals("0088005-GB", result.candidates().get(0).sku()),
                    () -> assertEquals(SemanticBridge.SEMANTIC_MODEL,
                            result.candidates().get(0).semanticState()),
                    () -> assertEquals(1, result.candidates().get(0).evidenceRefs().size(),
                            "可回核的引用保留"),
                    () -> assertTrue(result.unverifiableRefs().isEmpty()),
                    () -> assertEquals(120, audit.entries().get(0).promptTokens()),
                    () -> assertEquals(45, audit.entries().get(0).completionTokens()),
                    () -> assertEquals("tool_calls", audit.entries().get(0).finishReason()));
        } finally {
            server.stop(0);
        }
    }

    @Test
    @DisplayName("协议兼容 2/3：json 通道 —— 结构化 JSON 输出 + schema 校验")
    void jsonChannelProtocol() throws Exception {
        com.fasterxml.jackson.databind.node.ObjectNode content =
                com.fasterxml.jackson.databind.node.JsonNodeFactory.instance.objectNode();
        com.fasterxml.jackson.databind.node.ArrayNode cands = content.putArray("candidates");
        com.fasterxml.jackson.databind.node.ObjectNode cand = cands.addObject();
        cand.put("sku", "0088005-GB");
        cand.put("confidence", 0.8);
        cand.put("reason", "历史两例换件无反例");

        com.fasterxml.jackson.databind.node.ObjectNode body =
                com.fasterxml.jackson.databind.node.JsonNodeFactory.instance.objectNode();
        com.fasterxml.jackson.databind.node.ArrayNode choices = body.putArray("choices");
        com.fasterxml.jackson.databind.node.ObjectNode choice = choices.addObject();
        com.fasterxml.jackson.databind.node.ObjectNode message = choice.putObject("message");
        message.put("role", "assistant");
        message.put("content", content.toString());
        choice.put("finish_reason", "stop");
        body.putObject("usage").put("prompt_tokens", 100);
        body.putObject("usage").put("completion_tokens", 30);

        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/v1/chat/completions", ex -> {
            String reqBody = new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            assertTrue(reqBody.contains("json_object"), "json 通道应带 response_format");
            respond(ex, 200, body.toString());
        });
        server.start();
        try {
            ModelGatewayConfig cfg = new ModelGatewayConfig(
                    "http://127.0.0.1:" + server.getAddress().getPort() + "/v1",
                    API_KEY, "test-model", 3000, 2, "json");
            ModelGateway gateway = new ModelGateway(cfg);
            ModelCallAudit audit = new ModelCallAudit();
            SemanticBridge bridge = new SemanticBridge(gateway, audit);

            SemanticBridge.BridgeResult result =
                    bridge.askCandidates("TH-2", "泵管 替代件", sampleIndex());
            assertAll(
                    () -> assertFalse(result.degraded()),
                    () -> assertEquals("0088005-GB", result.candidates().get(0).sku()),
                    () -> assertEquals(0.8, result.candidates().get(0).confidence(), 1e-9));
        } finally {
            server.stop(0);
        }
    }

    @Test
    @DisplayName("协议兼容 3/3：端点不可达 —— 退避重试 ≤2 后降级，确定性通道仍给候选 SKU")
    void unreachableDegradesToDeterministic() throws Exception {
        int port;
        try (ServerSocket s = new ServerSocket(0)) {
            port = s.getLocalPort();
        } // 关闭 → 连接拒绝
        ModelGateway gateway = new ModelGateway(configFor("http://127.0.0.1:" + port + "/v1"));
        ModelCallAudit audit = new ModelCallAudit();
        SemanticBridge bridge = new SemanticBridge(gateway, audit);

        SemanticBridge.BridgeResult result =
                bridge.askCandidates("TH-3", "泵管 替代件 0088005", sampleIndex());
        assertAll(
                () -> assertTrue(result.degraded()),
                () -> assertEquals(SemanticBridge.DEGRADED_BANNER, result.banner(),
                        "窗口顶部明示「语义归因不可用，仅列候选 SKU，请人工选型」"),
                () -> assertFalse(result.candidates().isEmpty(), "确定性通道仍给出候选 SKU"),
                () -> assertTrue(result.candidates().stream()
                        .allMatch(c -> SemanticBridge.SEMANTIC_UNAVAILABLE.equals(c.semanticState()))),
                () -> assertEquals(1, audit.degradedCount()),
                () -> assertTrue(result.callResult().attempts() <= 3,
                        "重试次数不得超过 maxRetries+1：" + result.callResult().attempts()));
    }

    @Test
    @DisplayName("schema 不符：重试一次后降级，语义字段标 unavailable")
    void schemaMismatchRetriesOnceThenDegrades() throws Exception {
        AtomicInteger requests = new AtomicInteger();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/v1/chat/completions", ex -> {
            requests.incrementAndGet();
            respond(ex, 200, """
                    {"choices":[{"message":{"role":"assistant","content":"{\\"wrong\\":true}"}}],\
                    "usage":{"prompt_tokens":10,"completion_tokens":5}}
                    """);
        });
        server.start();
        try {
            ModelGateway gateway = new ModelGateway(configFor(
                    "http://127.0.0.1:" + server.getAddress().getPort() + "/v1"));
            ModelCallAudit audit = new ModelCallAudit();
            SemanticBridge bridge = new SemanticBridge(gateway, audit);

            SemanticBridge.BridgeResult result =
                    bridge.askCandidates("TH-4", "泵管 替代件", sampleIndex());
            assertAll(
                    // Task 32：探测 1 次（替身应答正常 → tools 保持启用）+ 主调用 schema 不符重试一次 = 3 次。
                    () -> assertEquals(3, requests.get(), "探测 1 次 + 解析失败重试一次 = 共 3 次请求"),
                    () -> assertTrue(result.degraded()),
                    () -> assertEquals(SemanticBridge.SEMANTIC_UNAVAILABLE,
                            result.candidates().stream()
                                    .findFirst().orElseThrow().semanticState()));
        } finally {
            server.stop(0);
        }
    }

    @Test
    @DisplayName("401 凭据无效：不重试直接降级，错误全文无 key 明文")
    void unauthorizedDoesNotRetryAndLeaksNothing() throws Exception {
        AtomicInteger requests = new AtomicInteger();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/v1/chat/completions", ex -> {
            requests.incrementAndGet();
            respond(ex, 401, "{\"error\":\"invalid key\"}");
        });
        server.start();
        try {
            ModelGateway gateway = new ModelGateway(configFor(
                    "http://127.0.0.1:" + server.getAddress().getPort() + "/v1"));
            ModelCallAudit audit = new ModelCallAudit();
            ModelGateway.ModelCallResult result = gateway.chat(
                    List.of(ModelGateway.ChatMessage.user("hi")), null, null);
            String everything = result.toString() + audit.dumpForLeakScan();
            assertAll(
                    () -> assertTrue(result.degraded()),
                    () -> assertEquals(1, requests.get(), "401 不可恢复，不重试"),
                    () -> assertFalse(everything.contains(API_KEY),
                            "审计与结果全文不得出现 key 明文：" + everything));
        } finally {
            server.stop(0);
        }
    }

    @Test
    @DisplayName("审计：字段齐全（成功与失败都记），endpointHost 不带凭据")
    void auditEntriesAreComplete() throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/v1/chat/completions", ex ->
                respond(ex, 200, """
                        {"choices":[{"message":{"role":"assistant","content":"{\\"candidates\\":[]}"}}],\
                        "usage":{"prompt_tokens":1,"completion_tokens":1}}
                        """));
        server.start();
        try {
            ModelGateway gateway = new ModelGateway(configFor(
                    "http://127.0.0.1:" + server.getAddress().getPort() + "/v1"));
            ModelCallAudit audit = new ModelCallAudit();
            SemanticBridge bridge = new SemanticBridge(gateway, audit);
            bridge.askCandidates("TH-5", "泵管", sampleIndex());

            ModelCallAudit.CallEntry entry = audit.entries().get(0);
            assertAll(
                    () -> assertEquals("TH-5", entry.threadId()),
                    () -> assertEquals("test-model", entry.model()),
                    () -> assertEquals("127.0.0.1", entry.endpointHost()),
                    () -> assertTrue(entry.keyPresent()),
                    () -> assertFalse(entry.at().isBlank()),
                    () -> assertTrue(entry.traceId().length() > 10),
                    () -> assertEquals(1, audit.count()));
        } finally {
            server.stop(0);
        }
    }

    // ------------------------------------------------------------------
    // 候选仲裁
    // ------------------------------------------------------------------

    @Test
    @DisplayName("仲裁：确定性结论不可替代；模型独有候选标「待人工选型」；冲突留痕")
    void arbitratorPrefersDeterministic() {
        Conclusion accepted = Conclusion.accepted("0088005", 1, "可用", List.of(), 1,
                "保内", "经验推断", null, "城东库");
        Conclusion rejected = Conclusion.rejected("0088006", 1, ReasonCode.NO_AVAILABLE_QTY,
                "可用为零", List.of(), List.of(), List.of());
        List<SemanticBridge.ModelCandidate> model = List.of(
                new SemanticBridge.ModelCandidate("0088005", 0.9, "厂商声明", List.of(),
                        SemanticBridge.SEMANTIC_MODEL),
                new SemanticBridge.ModelCandidate("0088006", 0.7, "历史换件", List.of(),
                        SemanticBridge.SEMANTIC_MODEL),
                new SemanticBridge.ModelCandidate("0088007-GB", 0.6, "目录备注", List.of(),
                        SemanticBridge.SEMANTIC_MODEL));

        CandidateArbitrator.ArbitrationResult r = CandidateArbitrator.arbitrate(List.of(accepted, rejected), model);

        // 合并规则：确定性 2 条全保留；模型候选与确定性同件号的不重复列行
        // （0088005 一致 → 无分歧；0088006 相左 → 留分歧痕）；只有模型独有的 0088007-GB 补一行。
        assertAll(
                () -> assertEquals(3, r.candidates().size(), "2 确定性 + 1 模型独有"),
                () -> assertEquals("DETERMINISTIC", r.candidates().get(0).origin()),
                () -> assertEquals("DETERMINISTIC", r.candidates().get(1).origin()),
                () -> assertEquals("MODEL_ONLY", r.candidates().get(2).origin()),
                () -> assertEquals(1, r.divergences().size()),
                () -> assertTrue(r.divergences().get(0).contains("0088006")),
                () -> assertTrue(r.divergences().get(0).contains("以确定性为准")));
        // MODEL_ONLY 候选（0088007-GB）标「待人工选型」，绝不进写回清单。
        CandidateArbitrator.ArbitratedCandidate modelOnly = r.candidates().stream()
                .filter(c -> c.sku().equals("0088007-GB")).findFirst().orElseThrow();
        assertTrue(modelOnly.note().contains("待人工选型"), modelOnly.note());
    }
}