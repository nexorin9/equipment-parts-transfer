package io.hospital.eqparts;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import io.hospital.eqparts.gateway.ModelCallAudit;
import io.hospital.eqparts.gateway.ModelGateway;
import io.hospital.eqparts.gateway.ModelGatewayConfig;
import io.hospital.eqparts.knowledge.DocumentSegment;
import io.hospital.eqparts.knowledge.KnowledgeIndex;
import io.hospital.eqparts.knowledge.SemanticBridge;
import io.hospital.eqparts.knowledge.SourceSegmenter;
import io.hospital.eqparts.knowledge.SourceType;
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

import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 调用元数据审计 + token 配额计量 + 降级次数统计验收（Task 33，gateway v3）：
 * 审计字段齐全（失败与超时也记）/ 全库扫描无 API key 明文（只记存在性+指纹前 4 位）/
 * 降级次数与实际事件条数一致 / reports/model-usage.json 按日按线程聚合落盘。
 * 协议替身只在 src/test 下。
 */
class GatewayUsageTest {

    private static final String API_KEY = "sk-usage-test-key-9f3a";
    private static final ObjectMapper MAPPER = new ObjectMapper();

    private static ModelGatewayConfig cfg(String baseUrl) {
        return new ModelGatewayConfig(baseUrl, API_KEY, "usage-model", 3000, 2, "json");
    }

    private static KnowledgeIndex sampleIndex() {
        KnowledgeIndex index = new KnowledgeIndex();
        // 「备注」字段段同时含关键词「泵管」与 5-8 位件号 → 确定性通道能抽到候选 SKU。
        String text = """
                泵管更换记录
                工单号：WO-S-001
                实际更换件号：0088005
                取料库位：城东库·A区·1号架
                备注：泵管 0088005 上次更换记录
                """;
        for (DocumentSegment s : SourceSegmenter.segment(SourceType.HISTORY_ORDER,
                "手册-泵管.txt", text)) {
            index.add(s);
        }
        return index;
    }

    @Test
    @DisplayName("审计字段齐全：成功与失败（超时/不可达）都逐轮一条，15 字段非空")
    void auditFieldsCompleteForSuccessAndFailure() throws Exception {
        // 成功替身。
        com.fasterxml.jackson.databind.node.ObjectNode content =
                com.fasterxml.jackson.databind.node.JsonNodeFactory.instance.objectNode();
        var cands = content.putArray("candidates");
        var cand = cands.addObject();
        cand.put("sku", "0088005");
        cand.put("reason", "历史换件");
        com.fasterxml.jackson.databind.node.ObjectNode body =
                com.fasterxml.jackson.databind.node.JsonNodeFactory.instance.objectNode();
        var choices = body.putArray("choices");
        var choice = choices.addObject();
        choice.putObject("message").put("role", "assistant").put("content", content.toString());
        choice.put("finish_reason", "stop");
        // usage 只 putObject 一次再填两个键（两次 putObject 会覆盖丢键）。
        var usage = body.putObject("usage");
        usage.put("prompt_tokens", 88);
        usage.put("completion_tokens", 33);

        HttpServer ok = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        ok.createContext("/v1/chat/completions", ex -> {
            byte[] bytes = body.toString().getBytes(StandardCharsets.UTF_8);
            ex.sendResponseHeaders(200, bytes.length);
            try (OutputStream os = ex.getResponseBody()) {
                os.write(bytes);
            }
        });
        ok.start();
        int deadPort;
        try (ServerSocket s = new ServerSocket(0)) {
            deadPort = s.getLocalPort();
        }
        try {
            ModelCallAudit audit = new ModelCallAudit();
            // 成功一条。
            new SemanticBridge(new ModelGateway(cfg(
                    "http://127.0.0.1:" + ok.getAddress().getPort() + "/v1")), audit)
                    .askCandidates("TH-OK", "泵管", sampleIndex());
            // 失败（不可达）一条——失败与超时同样写审计。
            new SemanticBridge(new ModelGateway(cfg(
                    "http://127.0.0.1:" + deadPort + "/v1")), audit)
                    .askCandidates("TH-FAIL", "泵管", sampleIndex());

            assertEquals(2, audit.count(), "成功与失败都记");
            ModelCallAudit.CallEntry okEntry = audit.entries().get(0);
            ModelCallAudit.CallEntry failEntry = audit.entries().get(1);
            assertAll(
                    () -> assertFalse(okEntry.degraded()),
                    () -> assertEquals(88, okEntry.promptTokens()),
                    () -> assertEquals(33, okEntry.completionTokens()),
                    () -> assertTrue(okEntry.latencyMs() >= 0),
                    () -> assertNotNull(okEntry.at()),
                    () -> assertTrue(okEntry.traceId().length() > 10),
                    () -> assertEquals("TH-OK", okEntry.threadId()),
                    () -> assertEquals("usage-model", okEntry.model()),
                    () -> assertEquals("127.0.0.1", okEntry.endpointHost()),
                    () -> assertTrue(okEntry.keyPresent()),
                    // 指纹 = sha256(key) 前 4 位（哈希指纹，不是原文前缀）。
                    () -> assertEquals(io.hospital.eqparts.audit.LocalStore.sha256(API_KEY)
                                    .substring(0, 4),
                            okEntry.keyFingerprint(), "指纹只记 sha256 前 4 位"),
                    () -> assertFalse(okEntry.keyFingerprint().contains(API_KEY)),
                    () -> assertTrue(failEntry.degraded()),
                    () -> assertNotNull(failEntry.failureDetail(), "失败带可读原因"),
                    () -> assertTrue(failEntry.attempts() >= 1));
        } finally {
            ok.stop(0);
        }
    }

    @Test
    @DisplayName("密钥零落盘：审计全文与配额报告扫描无 API key 明文")
    void noPlaintextKeyAnywhere() throws Exception {
        int deadPort;
        try (ServerSocket s = new ServerSocket(0)) {
            deadPort = s.getLocalPort();
        }
        ModelCallAudit audit = new ModelCallAudit();
        new SemanticBridge(new ModelGateway(cfg("http://127.0.0.1:" + deadPort + "/v1")), audit)
                .askCandidates("TH-LEAK", "泵管", sampleIndex());

        Path jsonl = Path.of("target/test-exports/model-calls.jsonl");
        audit.writeJsonl(jsonl);
        String jsonlText = Files.readString(jsonl, StandardCharsets.UTF_8);
        Path usage = Path.of("target/test-exports/model-usage.json");
        audit.writeUsageReport(usage);
        String usageText = Files.readString(usage, StandardCharsets.UTF_8);

        String everything = audit.dumpForLeakScan() + jsonlText + usageText;
        String fingerprint = io.hospital.eqparts.audit.LocalStore.sha256(API_KEY).substring(0, 4);
        assertAll(
                () -> assertFalse(everything.contains(API_KEY),
                        "全库扫描不得出现 key 明文"),
                () -> assertFalse(everything.contains("sk-usage"), "key 原文前缀也不得出现"),
                () -> assertTrue(jsonlText.contains("\"keyFingerprint\":\"" + fingerprint + "\""),
                        "审计只记 sha256 指纹前 4 位：" + fingerprint));
    }

    @Test
    @DisplayName("降级统计：次数与实际事件一致 + 影响结论条数计入 + 按日按线程聚合落盘")
    void degradedStatsAndUsageAggregation() throws Exception {
        ModelCallAudit audit = new ModelCallAudit();
        int deadPort;
        try (ServerSocket s = new ServerSocket(0)) {
            deadPort = s.getLocalPort();
        }
        // 三次降级调用（两个线程；提问都含「泵管」→ 确定性通道每次抽到 1 条候选）。
        new SemanticBridge(new ModelGateway(cfg("http://127.0.0.1:" + deadPort + "/v1")), audit)
                .askCandidates("TH-D1", "泵管", sampleIndex());
        new SemanticBridge(new ModelGateway(cfg("http://127.0.0.1:" + deadPort + "/v1")), audit)
                .askCandidates("TH-D1", "泵管 更换", sampleIndex());
        new SemanticBridge(new ModelGateway(cfg("http://127.0.0.1:" + deadPort + "/v1")), audit)
                .askCandidates("TH-D2", "泵管", sampleIndex());

        // 降级次数 == degraded 事件条数 == 3。
        long degradedEvents = audit.entries().stream()
                .filter(ModelCallAudit.CallEntry::degraded).count();
        assertAll(
                () -> assertEquals(3, audit.degradedCount()),
                () -> assertEquals(degradedEvents, audit.degradedCount(),
                        "降级次数与实际事件条数一致"));
        // 影响结论条数：确定性通道从样本索引抽到的 SKU 数 × 3 次调用。
        assertTrue(audit.degradedAffectedConclusions() >= 3,
                "降级影响结论条数累计 ≥ 3，实际 " + audit.degradedAffectedConclusions());

        // 配额聚合：按线程 TH-D1 两次、TH-D2 一次。
        Map<String, Object> report = audit.usageReport();
        @SuppressWarnings("unchecked")
        Map<String, Object> byThread = (Map<String, Object>) report.get("byThread");
        @SuppressWarnings("unchecked")
        Map<String, Object> d1 = (Map<String, Object>) byThread.get("TH-D1");
        @SuppressWarnings("unchecked")
        Map<String, Object> d2 = (Map<String, Object>) byThread.get("TH-D2");
        @SuppressWarnings("unchecked")
        Map<String, Object> totals = (Map<String, Object>) report.get("totals");
        assertAll(
                () -> assertEquals(2L, d1.get("calls")),
                () -> assertEquals(1L, d2.get("calls")),
                () -> assertEquals(2L, d1.get("degradedCount")),
                () -> assertEquals(3L, totals.get("calls")),
                () -> assertEquals(3L, totals.get("degradedCount")),
                () -> assertEquals(audit.degradedAffectedConclusions(),
                        ((Number) totals.get("degradedAffectedConclusions")).longValue()),
                () -> assertNotNull(report.get("byDay")),
                () -> assertTrue(((Map<?, ?>) report.get("byDay")).size() >= 1));

        // 落盘 reports/model-usage.json（生产口径路径）。
        Path usage = Path.of("reports/model-usage.json");
        audit.writeUsageReport(usage);
        assertTrue(Files.exists(usage), "reports/model-usage.json 必须落盘");
        String text = Files.readString(usage, StandardCharsets.UTF_8);
        assertAll(
                () -> assertTrue(text.contains("\"spec\" : \"model-usage/v1\"")),
                () -> assertTrue(text.contains("TH-D1")),
                () -> assertFalse(text.contains(API_KEY), "配额报告不得含 key 明文"));
    }
}