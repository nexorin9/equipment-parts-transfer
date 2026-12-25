package io.hospital.eqparts;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import io.hospital.eqparts.agent.AgentLoop;
import io.hospital.eqparts.agent.AgentTools;
import io.hospital.eqparts.agent.ContextProjector;
import io.hospital.eqparts.agent.EventRecord;
import io.hospital.eqparts.agent.ToolCatalog;
import io.hospital.eqparts.agent.ToolResult;
import io.hospital.eqparts.agent.TurnContext;
import io.hospital.eqparts.audit.InMemoryThreadRepository;
import io.hospital.eqparts.domain.AgentMode;
import io.hospital.eqparts.domain.Conclusion;
import io.hospital.eqparts.domain.DemandRequest;
import io.hospital.eqparts.domain.DispatchDraft;
import io.hospital.eqparts.domain.ReasonCode;
import io.hospital.eqparts.domain.SourceRef;
import io.hospital.eqparts.domain.Verdict;
import io.hospital.eqparts.gateway.ModelCallAudit;
import io.hospital.eqparts.gateway.ModelGateway;
import io.hospital.eqparts.gateway.ModelGatewayConfig;
import io.hospital.eqparts.knowledge.CandidateArbitrator;
import io.hospital.eqparts.knowledge.KnowledgeIndex;
import io.hospital.eqparts.knowledge.SemanticBridge;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 多轮上下文投影 + 追问不重复取数验收（Task 25，agent v2）：
 * 两轮追问工具调用零新增 / 窗口溢出按优先级裁剪且裁剪日志可查 /
 * 未结结论永不裁 / 换模型重跑同一问题结论不变且差异入审计 / 上下文无凭据。
 */
class AgentContextTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final String THREAD = "TH-CTX";

    private static DemandRequest request() {
        return new DemandRequest("WO-EXAMPLE-001", "EQ-EXAMPLE-001", "SN-EXAMPLE-001",
                "BS-200", "A", "2026-11-01",
                List.of(new DemandRequest.DemandItem("0088005", 1),
                        new DemandRequest.DemandItem("0088006", 1)));
    }

    private static ToolCatalog healthyCatalog() {
        return AgentTools.standard(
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
                args -> ToolResult.ok(Map.of("receiptNo", "RCPT-CTX")),
                args -> ToolResult.ok(Map.of()));
    }

    private static AgentLoop loop(InMemoryThreadRepository repo) {
        return new AgentLoop(healthyCatalog(), repo);
    }

    private static long toolCallCount(List<EventRecord> events) {
        return events.stream().filter(e -> e.type().equals("TOOL_CALL")).count();
    }

    @Test
    @DisplayName("三轮追问：第二、三轮取数调用次数为 0（计数打印），回答引用第一轮数据")
    void followUpDoesNotRefetch() {
        InMemoryThreadRepository repo = new InMemoryThreadRepository();
        repo.createThread(THREAD, "WO-EXAMPLE-001", "EQ-EXAMPLE-001", AgentMode.PLAN);
        AgentLoop agent = loop(repo);

        DispatchDraft draft = agent.runTurn(THREAD, new TurnContext(request(), "W1"));
        long callsAfterTurn1 = toolCallCount(repo.events(THREAD));
        assertTrue(callsAfterTurn1 >= 3, "第一轮应有取数调用（asset+parts×2）");
        System.out.println("[followup] 第一轮取数调用 = " + callsAfterTurn1);

        AgentLoop.FollowUpResult follow2 = agent.followUp(THREAD, "泵管现在能现取吗？", 5, 8000);
        long callsAfterFollow2 = toolCallCount(repo.events(THREAD));
        System.out.println("[followup] 第二轮新增取数调用 = " + follow2.newToolCalls()
                + "（累计 " + callsAfterFollow2 + "）");

        AgentLoop.FollowUpResult follow3 = agent.followUp(THREAD, "那占用的是哪张工单？", 5, 8000);
        long callsAfterFollow3 = toolCallCount(repo.events(THREAD));
        System.out.println("[followup] 第三轮新增取数调用 = " + follow3.newToolCalls()
                + "（累计 " + callsAfterFollow3 + "）");

        assertAll(
                () -> assertEquals(0, follow2.newToolCalls(), "第二轮不得发起新取数调用"),
                () -> assertEquals(0, follow3.newToolCalls(), "第三轮不得发起新取数调用"),
                () -> assertEquals(callsAfterTurn1, callsAfterFollow3,
                        "事件账里 TOOL_CALL 计数三轮追问前后不变"),
                () -> assertEquals(draft.conclusions().size(), follow2.conclusions().size(),
                        "回答引用第一轮缓存结论"),
                () -> assertEquals(draft.conclusions().size(), follow3.conclusions().size()),
                () -> assertTrue(repo.events(THREAD).stream()
                        .filter(e -> e.type().equals("QUESTION_ASKED")).count() >= 2,
                        "两轮追问都留痕"),
                () -> assertTrue(repo.events(THREAD).stream()
                        .anyMatch(e -> e.type().equals("CONTEXT_PROJECTED")
                                && e.payload().contains("token估算=")),
                        "投影条数与 token 估算落盘"),
                () -> assertTrue(repo.events(THREAD).stream()
                        .anyMatch(e -> e.type().equals("FOLLOWUP_ANSWERED")
                                && e.payload().contains("新增取数调用 0 次"))));
    }

    @Test
    @DisplayName("投影条数与 token 估算不超配置上限（裁剪后仍超限则保最小上下文）")
    void projectionWithinConfiguredLimit() {
        InMemoryThreadRepository repo = new InMemoryThreadRepository();
        repo.createThread(THREAD, "WO-EXAMPLE-001", "EQ-EXAMPLE-001", AgentMode.PLAN);
        AgentLoop agent = loop(repo);
        agent.runTurn(THREAD, new TurnContext(request(), "W1"));
        for (int i = 2; i <= 6; i++) {
            repo.appendEvent(THREAD, "TURN_STARTED", "第 " + i + " 轮提问");
            repo.appendEvent(THREAD, "QUESTION_ASKED", "第 " + i + " 轮问题内容填充一些字符");
        }
        int maxChars = 2000;
        ContextProjector.Projection projection = ContextProjector.project(
                THREAD, repo, healthyCatalog(), "你是备件调拨协办", 2, maxChars);
        assertAll(
                () -> assertTrue(projection.estimatedTokens() <= maxChars,
                        "投影 token 估算 " + projection.estimatedTokens() + " 不得超上限 " + maxChars),
                () -> assertTrue(projection.keptTurns() <= 2),
                () -> assertFalse(projection.trimLog().isEmpty(), "裁剪记录可查"));
    }

    @Test
    @DisplayName("换机器追问不串用上一台的件号：两台机器各自线程，结论与投影互不 contamination")
    void crossMachineFollowUpDoesNotLeakSkus() {
        InMemoryThreadRepository repo = new InMemoryThreadRepository();
        repo.createThread("TH-A", "WO-EXAMPLE-001", "EQ-EXAMPLE-001", AgentMode.PLAN);
        repo.createThread("TH-B", "WO-EXAMPLE-002", "EQ-EXAMPLE-002", AgentMode.PLAN);

        // 机器 A：0088005 / 0088006；机器 B：0077001（另一台血球仪的件号）。
        DemandRequest reqA = request();
        DemandRequest reqB = new DemandRequest("WO-EXAMPLE-002", "EQ-EXAMPLE-002",
                "SN-EXAMPLE-002", "XS-800", "B", "2026-11-02",
                List.of(new DemandRequest.DemandItem("0077001", 1)));
        ToolCatalog catalogB = AgentTools.standard(
                args -> ToolResult.ok(Map.of("assetNo", "EQ-EXAMPLE-002", "model", "XS-800",
                        "suffix", "B", "serialNo", "SN-EXAMPLE-002",
                        "warrantyFrom", "2026-01-01", "warrantyTo", "2026-12-31",
                        "vendor", "示例医疗", "contractNo", "HT-EXAMPLE-002")),
                args -> ToolResult.ok(Map.of("sku", args.get("sku"), "onHand", 3, "reserved", 1,
                        "inTransitEta", "", "location", "城南库·B区·2号架")),
                args -> ToolResult.ok(Map.of()),
                args -> ToolResult.ok(List.of()),
                args -> ToolResult.ok(Map.of("receiptNo", "RCPT-B")),
                args -> ToolResult.ok(Map.of()));

        new AgentLoop(healthyCatalog(), repo).runTurn("TH-A", new TurnContext(reqA, "W1"));
        new AgentLoop(catalogB, repo).runTurn("TH-B", new TurnContext(reqB, "W2"));

        AgentLoop.FollowUpResult followA =
                new AgentLoop(healthyCatalog(), repo).followUp("TH-A", "A 机器泵管呢？", 5, 8000);
        AgentLoop.FollowUpResult followB =
                new AgentLoop(catalogB, repo).followUp("TH-B", "B 机器呢？", 5, 8000);

        String answerA = followA.conclusions().stream().map(Conclusion::sku)
                .reduce((x, y) -> x + "," + y).orElse("");
        String answerB = followB.conclusions().stream().map(Conclusion::sku)
                .reduce((x, y) -> x + "," + y).orElse("");
        String projectionA = followA.projection().messages().stream()
                .map(ModelGateway.ChatMessage::content).reduce((x, y) -> x + y).orElse("");
        String projectionB = followB.projection().messages().stream()
                .map(ModelGateway.ChatMessage::content).reduce((x, y) -> x + y).orElse("");

        assertAll(
                () -> assertTrue(answerA.contains("0088005"), answerA),
                () -> assertFalse(answerA.contains("0077001"), "A 的追问不得串用 B 的件号：" + answerA),
                () -> assertTrue(answerB.contains("0077001"), answerB),
                () -> assertFalse(answerB.contains("0088005"), "B 的追问不得串用 A 的件号：" + answerB),
                () -> assertFalse(projectionA.contains("0077001"), "A 的上下文投影不得含 B 件号"),
                () -> assertFalse(projectionB.contains("0088005"), "B 的上下文投影不得含 A 件号"),
                () -> assertTrue(projectionA.contains("EQ-EXAMPLE-001")),
                () -> assertTrue(projectionB.contains("EQ-EXAMPLE-002")));
    }

    @Test
    @DisplayName("窗口溢出：按优先级裁剪（最旧轮先裁），裁剪日志记录裁掉了什么")
    void windowOverflowTrimsByPriority() {
        InMemoryThreadRepository repo = new InMemoryThreadRepository();
        repo.createThread(THREAD, "WO-EXAMPLE-001", "EQ-EXAMPLE-001", AgentMode.PLAN);
        AgentLoop agent = loop(repo);
        agent.runTurn(THREAD, new TurnContext(request(), "W1"));

        // 模拟后续 5 轮问答（只留痕不取数）。
        for (int i = 2; i <= 6; i++) {
            repo.appendEvent(THREAD, "TURN_STARTED", "第 " + i + " 轮提问");
            repo.appendEvent(THREAD, "QUESTION_ASKED", "第 " + i + " 轮问题内容");
        }

        ContextProjector.Projection projection = ContextProjector.project(
                THREAD, repo, healthyCatalog(), "你是备件调拨协办", 2, 100_000);
        assertAll(
                () -> assertEquals(2, projection.keptTurns(), "只保留最近 2 轮"),
                () -> assertFalse(projection.trimLog().isEmpty(), "裁掉的要记日志"),
                () -> assertTrue(projection.trimLog().stream().anyMatch(l -> l.contains("裁掉")),
                        projection.trimLog().toString()),
                () -> assertTrue(projection.messages().get(0).content().contains("可用工具"),
                        "工具摘要永不裁"),
                () -> assertTrue(projection.estimatedTokens() > 0));

        // 字符预算裁剪：预算极小 → 裁得更多，仍有日志。
        ContextProjector.Projection tight = ContextProjector.project(
                THREAD, repo, healthyCatalog(), "你是备件调拨协办", 10, 50);
        assertTrue(tight.trimLog().size() >= projection.trimLog().size(),
                "预算更紧裁得更多或持平");
    }

    @Test
    @DisplayName("未结结论（拒判/待人工）永不裁：裁剪后仍在系统提示里")
    void openConclusionsNeverTrimmed() {
        InMemoryThreadRepository repo = new InMemoryThreadRepository();
        repo.createThread(THREAD, "WO-EXAMPLE-001", "EQ-EXAMPLE-001", AgentMode.PLAN);
        // 造一个带拒判结论的草稿（0088006 资产不符）。
        List<Conclusion> conclusions = List.of(
                Conclusion.accepted("0088005", 1, "可用 1 件", List.of(
                        SourceRef.fileCell("x.xlsx", null, 3, "在库量", "2")), 1,
                        "保内", "经验推断", null, "城东库"),
                Conclusion.rejected("0088006", 1, ReasonCode.ASSET_MISMATCH,
                        "资产编号与工单不符", List.of(), List.of(), List.of()));
        DispatchDraft draft = new DispatchDraft("DRAFT-CTX", "2026-12-20 12:00:00", "起草",
                "WO-EXAMPLE-001", "EQ-EXAMPLE-001", "BS-200", "A", "2026-11-01",
                "ctx-test", null, 2, conclusions,
                new DispatchDraft.Summary(2, 1, 1, 0),
                new DispatchDraft.SubmitGate(false, "未确认", 0));
        try {
            repo.updateIfStatus(THREAD, io.hospital.eqparts.domain.ThreadStatus.IDLE,
                    io.hospital.eqparts.domain.ThreadStatus.RUNNING, null);
            repo.updateIfStatus(THREAD, io.hospital.eqparts.domain.ThreadStatus.RUNNING,
                    io.hospital.eqparts.domain.ThreadStatus.DRAFTED, MAPPER.writeValueAsString(draft));
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
        for (int i = 2; i <= 5; i++) {
            repo.appendEvent(THREAD, "TURN_STARTED", "第 " + i + " 轮");
        }

        ContextProjector.Projection projection = ContextProjector.project(
                THREAD, repo, healthyCatalog(), "协办", 1, 100_000);
        String system = projection.messages().get(0).content();
        assertAll(
                () -> assertTrue(system.contains("0088006"), "拒判结论必须在上下文里：" + system),
                () -> assertTrue(system.contains("未结结论"), "未结结论区块"),
                () -> assertTrue(system.contains("资产编号与工单不符"), "拒判原因带进去"));
    }

    @Test
    @DisplayName("换模型重跑同一问题：确定性结论不变，模型差异记录入审计")
    void modelSwitchKeepsDeterministicConclusions() throws Exception {
        // 模型 A：本地替身返回候选（Jackson 构造响应，避免手写转义漂移）。
        com.fasterxml.jackson.databind.node.ObjectNode content =
                com.fasterxml.jackson.databind.node.JsonNodeFactory.instance.objectNode();
        com.fasterxml.jackson.databind.node.ArrayNode cands = content.putArray("candidates");
        com.fasterxml.jackson.databind.node.ObjectNode cand = cands.addObject();
        cand.put("sku", "0088005-GB");
        cand.put("confidence", 0.9);
        cand.put("reason", "厂商声明");
        com.fasterxml.jackson.databind.node.ObjectNode bodyA =
                com.fasterxml.jackson.databind.node.JsonNodeFactory.instance.objectNode();
        com.fasterxml.jackson.databind.node.ArrayNode choices = bodyA.putArray("choices");
        com.fasterxml.jackson.databind.node.ObjectNode choice = choices.addObject();
        com.fasterxml.jackson.databind.node.ObjectNode message = choice.putObject("message");
        message.put("role", "assistant");
        message.put("content", content.toString());
        choice.put("finish_reason", "stop");
        bodyA.putObject("usage").put("prompt_tokens", 10);
        bodyA.putObject("usage").put("completion_tokens", 5);

        HttpServer modelA = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        modelA.createContext("/v1/chat/completions", ex -> {
            byte[] bytes = bodyA.toString().getBytes(StandardCharsets.UTF_8);
            ex.sendResponseHeaders(200, bytes.length);
            try (OutputStream os = ex.getResponseBody()) {
                os.write(bytes);
            }
        });
        modelA.start();
        int deadPort;
        try (ServerSocket s = new ServerSocket(0)) {
            deadPort = s.getLocalPort();
        }

        // 同一份确定性结论（判定内核产物，与模型无关）。
        List<Conclusion> deterministic = List.of(
                Conclusion.accepted("0088005", 1, "可用", List.of(), 1, "保内", "经验推断", null, "城东库"));
        KnowledgeIndex index = new KnowledgeIndex();

        // 模型 A 在位。
        ModelCallAudit auditA = new ModelCallAudit();
        SemanticBridge bridgeA = new SemanticBridge(new ModelGateway(new ModelGatewayConfig(
                "http://127.0.0.1:" + modelA.getAddress().getPort() + "/v1",
                "KEY-A", "qwen-local-14b", 3000, 1, "auto")), auditA);
        SemanticBridge.BridgeResult resultA = bridgeA.askCandidates(THREAD, "泵管 替代件", index);

        // 换成本地小模型 B（不可达 → 降级确定性通道）。
        ModelCallAudit auditB = new ModelCallAudit();
        SemanticBridge bridgeB = new SemanticBridge(new ModelGateway(new ModelGatewayConfig(
                "http://127.0.0.1:" + deadPort + "/v1",
                "KEY-B", "local-small-1b", 800, 1, "auto")), auditB);
        SemanticBridge.BridgeResult resultB = bridgeB.askCandidates(THREAD, "泵管 替代件", index);

        // 仲裁：确定性结论在两次运行里完全一致（模型只影响候选提示）。
        CandidateArbitrator.ArbitrationResult arbA =
                CandidateArbitrator.arbitrate(deterministic, resultA.candidates());
        CandidateArbitrator.ArbitrationResult arbB =
                CandidateArbitrator.arbitrate(deterministic, resultB.candidates());
        List<CandidateArbitrator.ArbitratedCandidate> detA = arbA.candidates().stream()
                .filter(c -> "DETERMINISTIC".equals(c.origin())).toList();
        List<CandidateArbitrator.ArbitratedCandidate> detB = arbB.candidates().stream()
                .filter(c -> "DETERMINISTIC".equals(c.origin())).toList();
        assertAll(
                () -> assertEquals(detA, detB, "换模型后确定性结论不变"),
                () -> assertEquals(1, detA.size()),
                // 差异入审计：两次调用的 model / degraded 状态不同，都留痕。
                () -> assertEquals(1, auditA.count()),
                () -> assertEquals(1, auditB.count()),
                () -> assertEquals("qwen-local-14b", auditA.entries().get(0).model()),
                () -> assertEquals("local-small-1b", auditB.entries().get(0).model()),
                () -> assertFalse(auditA.entries().get(0).degraded()),
                () -> assertTrue(auditB.entries().get(0).degraded()),
                () -> assertTrue(resultB.degraded(), "模型 B 不可达 → 降级"));
        modelA.stop(0);
    }

    @Test
    @DisplayName("上下文全文扫描无凭据：投影消息 + 事件账不含 API key / token 明文")
    void contextContainsNoCredentials() {
        InMemoryThreadRepository repo = new InMemoryThreadRepository();
        repo.createThread(THREAD, "WO-EXAMPLE-001", "EQ-EXAMPLE-001", AgentMode.PLAN);
        AgentLoop agent = loop(repo);
        agent.runTurn(THREAD, new TurnContext(request(), "W1"));
        AgentLoop.FollowUpResult follow = agent.followUp(THREAD, "泵管呢？", 5, 8000);

        StringBuilder all = new StringBuilder();
        for (ModelGateway.ChatMessage m : follow.projection().messages()) {
            all.append(m.role()).append(':').append(m.content()).append('\n');
        }
        for (EventRecord e : repo.events(THREAD)) {
            all.append(e.type()).append(':').append(e.payload()).append('\n');
        }
        String scan = all.toString();
        // 查的是凭据形态（头/键值/口令赋值），不是「token估算」这类统计字样。
        assertAll(
                () -> assertFalse(scan.contains("Bearer"), "上下文不得出现凭据头"),
                () -> assertFalse(scan.toLowerCase().contains("api_key"), "上下文不得出现 api_key"),
                () -> assertFalse(scan.contains("token="), "上下文不得出现 token 赋值形态"),
                () -> assertFalse(scan.toLowerCase().contains("password"), "上下文不得出现口令"),
                () -> assertFalse(scan.contains("sk-"), "上下文不得出现 key 前缀"));
        assertNotNull(follow.projection());
    }
}