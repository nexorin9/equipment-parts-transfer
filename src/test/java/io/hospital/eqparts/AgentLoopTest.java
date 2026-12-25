package io.hospital.eqparts;

import io.hospital.eqparts.agent.AgentLoop;
import io.hospital.eqparts.agent.AgentThreadRecord;
import io.hospital.eqparts.agent.AgentTools;
import io.hospital.eqparts.agent.EventRecord;
import io.hospital.eqparts.agent.IllegalThreadTransitionException;
import io.hospital.eqparts.agent.SubmitOutcome;
import io.hospital.eqparts.agent.ToolCatalog;
import io.hospital.eqparts.agent.ToolResult;
import io.hospital.eqparts.agent.TurnContext;
import io.hospital.eqparts.audit.InMemoryThreadRepository;
import io.hospital.eqparts.audit.ThreadRepository;
import io.hospital.eqparts.binding.SubmitGateEvaluator.ItemConfirmation;
import io.hospital.eqparts.domain.AgentMode;
import io.hospital.eqparts.domain.ConfirmState;
import io.hospital.eqparts.domain.DemandRequest;
import io.hospital.eqparts.domain.DispatchDraft;
import io.hospital.eqparts.domain.ReasonCode;
import io.hospital.eqparts.domain.ThreadStatus;
import io.hospital.eqparts.domain.Verdict;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Agent 内核验收（Task 8）：单循环四步、挂起 / 恢复、越权拒绝、
 * 非法迁移抛错留痕、单工具失败不拖累整轮。
 */
class AgentLoopTest {

    private static final String THREAD = "TH-001";

    private ThreadRepository repo;
    private AtomicInteger submitCalls;

    private static DemandRequest request() {
        return new DemandRequest("WO-EXAMPLE-001", "EQ-EXAMPLE-001", "SN-EXAMPLE-001",
                "BS-200", "A", "2026-11-01",
                List.of(new DemandRequest.DemandItem("0088005", 1),
                        new DemandRequest.DemandItem("0088006", 1)));
    }

    /** 正常替身工具：资产 / 库存 / 保修 / 历史 / 草稿 / 写回。 */
    private ToolCatalog healthyCatalog() {
        submitCalls = new AtomicInteger();
        return AgentTools.standard(
                args -> ToolResult.ok(Map.of(
                        "assetNo", "EQ-EXAMPLE-001", "model", "BS-200", "suffix", "A",
                        "serialNo", "SN-EXAMPLE-001", "warrantyFrom", "2026-01-01",
                        "warrantyTo", "2026-12-31", "vendor", "示例医疗",
                        "contractNo", "HT-EXAMPLE-001")),
                args -> ToolResult.ok(Map.of(
                        "sku", args.get("sku"), "onHand", 2, "reserved", 1,
                        "inTransitEta", "", "location", "城东库·A区·1号架")),
                args -> ToolResult.ok(Map.of("clauses", "整机保修 12 个月，泵管属保内部件")),
                args -> ToolResult.ok(List.of()),
                args -> {
                    submitCalls.incrementAndGet();
                    return ToolResult.ok(Map.of(
                            "receiptNo", "RCPT-EXAMPLE-001",
                            "acceptedAt", "2026-12-20 10:00:00",
                            "state", "ACCEPTED"));
                },
                args -> ToolResult.ok(Map.of("saved", true)));
    }

    @BeforeEach
    void setUp() {
        repo = new InMemoryThreadRepository();
        repo.createThread(THREAD, "WO-EXAMPLE-001", "EQ-EXAMPLE-001", AgentMode.PLAN);
    }

    private AgentLoop loop(ToolCatalog catalog) {
        return new AgentLoop(catalog, repo);
    }

    @Test
    @DisplayName("一轮四步：取数 → 判定 → 草稿落盘 → 挂起待确认；事件账按序留痕")
    void runTurnDraftsAndSuspends() {
        DispatchDraft draft = loop(healthyCatalog()).runTurn(THREAD, new TurnContext(request(), "W1"));

        AgentThreadRecord after = repo.loadThread(THREAD);
        assertAll(
                () -> assertEquals(2, draft.summary().total()),
                () -> assertEquals(2, draft.summary().accept()),
                () -> assertEquals(ThreadStatus.AWAITING_CONFIRMATION, after.status()),
                () -> assertTrue(after.draftJson().contains("DRAFT-WO-EXAMPLE-001"),
                        "草稿 JSON 必须落进线程账"));

        List<EventRecord> events = repo.events(THREAD);
        List<String> types = events.stream().map(EventRecord::type).toList();
        assertAll(
                () -> assertTrue(types.indexOf("TURN_STARTED") < types.indexOf("TOOL_CALL")),
                () -> assertTrue(types.indexOf("TOOL_CALL") < types.indexOf("TOOL_RESULT"),
                        "工具调用先于其结果落盘"),
                () -> assertTrue(types.indexOf("TOOL_CALL") < types.indexOf("DRAFT_SAVED"),
                        "工具调用先于草稿落盘"),
                () -> assertTrue(types.contains("SUSPENDED")),
                () -> assertEquals(types.size(), events.stream().map(EventRecord::seq).distinct().count(),
                        "seq 单调不重"));
        // 挂起时未经勾选：闸门关闭且外发计数 0。
        assertFalse(draft.submitGate().open());
        assertEquals(0, draft.submitGate().externalCalls());
        assertEquals(0, submitCalls.get());
    }

    @Test
    @DisplayName("挂起 / 恢复：勾选完成 + 递交模式 → 外发写回拿回执号，线程到 COMPLETED")
    void resumeAfterConfirmationSubmits() {
        loop(healthyCatalog()).runTurn(THREAD, new TurnContext(request(), "W1"));

        // 未切到递交模式：恢复被拒（模式闸门在前），线程留在待确认，外发 0。
        SubmitOutcome blockedByMode = loop(healthyCatalog()).resume(THREAD,
                List.of(new ItemConfirmation("0088005", ConfirmState.CONFIRMED, false, "张工", "2026-12-20"),
                        new ItemConfirmation("0088006", ConfirmState.CONFIRMED, false, "张工", "2026-12-20")),
                "张工");
        assertAll(
                () -> assertFalse(blockedByMode.submitted()),
                () -> assertTrue(blockedByMode.rejectionReason().contains("递交"),
                        blockedByMode.rejectionReason()),
                () -> assertEquals(0, blockedByMode.externalCalls()),
                () -> assertEquals(ThreadStatus.AWAITING_CONFIRMATION, repo.loadThread(THREAD).status()));

        // 切到递交模式 → 恢复递交。
        repo.setMode(THREAD, AgentMode.EDIT);
        SubmitOutcome outcome = loop(healthyCatalog()).resume(THREAD,
                List.of(new ItemConfirmation("0088005", ConfirmState.CONFIRMED, false, "张工", "2026-12-20"),
                        new ItemConfirmation("0088006", ConfirmState.CONFIRMED, false, "张工", "2026-12-20")),
                "张工");
        assertAll(
                () -> assertTrue(outcome.submitted()),
                () -> assertEquals("RCPT-EXAMPLE-001", outcome.receiptNo()),
                () -> assertEquals(1, outcome.externalCalls()),
                () -> assertEquals(1, submitCalls.get()),
                () -> assertEquals(ThreadStatus.COMPLETED, repo.loadThread(THREAD).status()));

        List<String> types = repo.events(THREAD).stream().map(EventRecord::type).toList();
        assertAll(
                () -> assertTrue(types.contains("CONFIRMED"), "确认要留「谁 / 何时 / 哪几条」"),
                () -> assertTrue(types.contains("RECEIPT")),
                () -> assertTrue(types.indexOf("SUBMITTED") < types.indexOf("RECEIPT"),
                        "外发先于回执留痕"));
    }

    @Test
    @DisplayName("闸门未过（有件未勾选）：恢复被拒，写回客户端根本不被调用")
    void resumeBlockedByGateNeverCallsWriteback() {
        loop(healthyCatalog()).runTurn(THREAD, new TurnContext(request(), "W1"));
        repo.setMode(THREAD, AgentMode.EDIT);

        SubmitOutcome outcome = loop(healthyCatalog()).resume(THREAD,
                List.of(new ItemConfirmation("0088005", ConfirmState.CONFIRMED, false, "张工", "2026-12-20")),
                "张工");
        assertAll(
                () -> assertFalse(outcome.submitted()),
                () -> assertEquals(0, outcome.externalCalls()),
                () -> assertEquals(0, submitCalls.get(), "闸门未过不得触达写回工具"),
                () -> assertEquals(ThreadStatus.AWAITING_CONFIRMATION, repo.loadThread(THREAD).status()));
        assertTrue(repo.events(THREAD).stream().anyMatch(e -> e.type().equals("GATE_BLOCKED")));
    }

    @Test
    @DisplayName("进程重启后仍能从恢复点继续：状态与草稿全部由存储重建")
    void resumeSurvivesRestart() {
        loop(healthyCatalog()).runTurn(THREAD, new TurnContext(request(), "W1"));
        repo.setMode(THREAD, AgentMode.EDIT);

        // 模拟重启：换一个全新的 AgentLoop（同一份存储），内存里的旧对象全部丢弃。
        AgentLoop restarted = new AgentLoop(healthyCatalog(), repo);
        SubmitOutcome outcome = restarted.resume(THREAD,
                List.of(new ItemConfirmation("0088005", ConfirmState.CONFIRMED, false, "张工", "2026-12-20"),
                        new ItemConfirmation("0088006", ConfirmState.CONFIRMED, false, "张工", "2026-12-20")),
                "张工");
        assertAll(
                () -> assertTrue(outcome.submitted()),
                () -> assertEquals("RCPT-EXAMPLE-001", outcome.receiptNo()),
                () -> assertEquals(ThreadStatus.COMPLETED, repo.loadThread(THREAD).status()));
    }

    @Test
    @DisplayName("单工具失败不拖累整轮：失败件标「未取到」，其余件照常出结论")
    void singleToolFailureIsIsolated() {
        ToolCatalog catalog = AgentTools.standard(
                args -> ToolResult.ok(Map.of(
                        "assetNo", "EQ-EXAMPLE-001", "model", "BS-200", "suffix", "A",
                        "serialNo", "SN-EXAMPLE-001", "warrantyFrom", "2026-01-01",
                        "warrantyTo", "2026-12-31", "vendor", "示例医疗",
                        "contractNo", "HT-EXAMPLE-001")),
                args -> {
                    if ("0088006".equals(args.get("sku"))) {
                        throw new IllegalStateException("连接超时");
                    }
                    return ToolResult.ok(Map.of(
                            "sku", args.get("sku"), "onHand", 2, "reserved", 1,
                            "inTransitEta", "", "location", "城东库·A区·1号架"));
                },
                args -> ToolResult.ok(Map.of()),
                args -> ToolResult.ok(List.of()),
                args -> ToolResult.ok(Map.of("receiptNo", "RCPT-X")),
                args -> ToolResult.ok(Map.of()));

        DispatchDraft draft = loop(catalog).runTurn(THREAD, new TurnContext(request(), "W1"));

        DispatchDraft.Summary s = draft.summary();
        var ok = draft.conclusions().stream()
                .filter(c -> c.sku().equals("0088005")).findFirst().orElseThrow();
        var failed = draft.conclusions().stream()
                .filter(c -> c.sku().equals("0088006")).findFirst().orElseThrow();
        assertAll(
                () -> assertEquals(Verdict.ACCEPT, ok.verdict(), "好件照常判定"),
                () -> assertEquals(Verdict.UNRESOLVED, failed.verdict()),
                () -> assertEquals(ReasonCode.NOT_FETCHED, failed.reason()),
                () -> assertTrue(failed.detail().contains("未取到"), failed.detail()),
                () -> assertEquals(1, s.accept()),
                () -> assertEquals(1, s.unresolved()),
                () -> assertEquals(0, s.reject(), "工具失败不是拒判，是「未取到」"));
        assertTrue(repo.events(THREAD).stream()
                .anyMatch(e -> e.type().equals("TOOL_FAILED") && e.payload().contains("0088006")));
    }

    @Test
    @DisplayName("资产读取失败：全部件标「未取到」，绝不编造库存数值")
    void assetToolFailureMarksAllUnresolved() {
        ToolCatalog catalog = AgentTools.standard(
                args -> {
                    throw new IllegalStateException("401 凭据无效");
                },
                args -> ToolResult.ok(Map.of("sku", args.get("sku"), "onHand", 9, "reserved", 0)),
                args -> ToolResult.ok(Map.of()),
                args -> ToolResult.ok(List.of()),
                args -> ToolResult.ok(Map.of()),
                args -> ToolResult.ok(Map.of()));

        DispatchDraft draft = loop(catalog).runTurn(THREAD, new TurnContext(request(), "W1"));
        assertAll(
                () -> assertEquals(2, draft.summary().unresolved()),
                () -> assertEquals(0, draft.summary().accept()),
                () -> assertTrue(draft.conclusions().stream()
                        .allMatch(c -> c.reason() == ReasonCode.NOT_FETCHED)));
    }

    @Test
    @DisplayName("查模式一轮：只给结论不起草，线程回到空闲，无外发")
    void askModeEvaluatesWithoutDrafting() {
        repo.setMode(THREAD, AgentMode.ASK);
        DispatchDraft draft = loop(healthyCatalog()).runTurn(THREAD, new TurnContext(request(), "W1"));
        AgentThreadRecord after = repo.loadThread(THREAD);
        assertAll(
                () -> assertEquals(2, draft.summary().total()),
                () -> assertEquals("查", draft.mode()),
                () -> assertEquals(ThreadStatus.IDLE, after.status(), "查模式一轮结束回到空闲"),
                () -> assertFalse(draft.submitGate().open()),
                () -> assertEquals(0, submitCalls.get()));
        assertTrue(repo.events(THREAD).stream().anyMatch(e -> e.type().equals("QUERY_ONLY")));
    }

    @Test
    @DisplayName("非法状态迁移：DRAFTED 直跳 SUBMITTED 抛错并在事件账留痕")
    void illegalTransitionThrowsAndLeavesTrace() {
        // 直接对存储做非法迁移：DRAFTED 不允许 → SUBMITTED。
        repo.updateIfStatus(THREAD, ThreadStatus.IDLE, ThreadStatus.RUNNING, null);
        repo.updateIfStatus(THREAD, ThreadStatus.RUNNING, ThreadStatus.DRAFTED, "{}");
        AgentLoop agent = loop(healthyCatalog());

        // 经循环恢复：线程在 DRAFTED（未挂起到待确认），resume 非法 → 抛错并留痕。
        assertThrows(IllegalThreadTransitionException.class, () -> agent.resume(THREAD,
                List.of(new ItemConfirmation("0088005", ConfirmState.CONFIRMED, false, "张工", "x"),
                        new ItemConfirmation("0088006", ConfirmState.CONFIRMED, false, "张工", "x")),
                "张工"));
        assertTrue(repo.events(THREAD).stream()
                        .anyMatch(e -> e.type().equals("ILLEGAL_TRANSITION")),
                "非法迁移必须在事件账留痕");

        // 状态机表本身：DRAFTED → SUBMITTED 不在合法边里。
        assertFalse(ThreadStatus.DRAFTED.canTransitionTo(ThreadStatus.SUBMITTED));
        assertTrue(ThreadStatus.DRAFTED.canTransitionTo(ThreadStatus.AWAITING_CONFIRMATION));

        // 经循环的非法跳转（RUNNING 线程重复 runTurn 之外再手动跳）：留痕可查。
        repo.appendEvent(THREAD, "TEST", "占位");
        IllegalThreadTransitionException ex = new IllegalThreadTransitionException(
                THREAD, ThreadStatus.DRAFTED, ThreadStatus.SUBMITTED);
        assertTrue(ex.getMessage().contains("已出草稿"), ex.getMessage());
        assertTrue(ex.getMessage().contains("待人工确认"), "要列出合法去向：" + ex.getMessage());
    }

    @Test
    @DisplayName("并发 CAS：同一迁移两次调用只有一次成功")
    void concurrentCasOnlyOneWins() {
        repo.updateIfStatus(THREAD, ThreadStatus.IDLE, ThreadStatus.RUNNING, null);
        boolean first = repo.updateIfStatus(THREAD, ThreadStatus.RUNNING, ThreadStatus.DRAFTED, "{}");
        boolean second = repo.updateIfStatus(THREAD, ThreadStatus.RUNNING, ThreadStatus.DRAFTED, "{}");
        assertAll(
                () -> assertTrue(first),
                () -> assertFalse(second, "状态已被移走，第二次 CAS 必须落败"),
                () -> assertEquals(ThreadStatus.DRAFTED, repo.loadThread(THREAD).status()));
    }
}