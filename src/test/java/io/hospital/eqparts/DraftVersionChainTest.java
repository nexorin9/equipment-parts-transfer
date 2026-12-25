package io.hospital.eqparts;

import io.hospital.eqparts.agent.AgentLoop;
import io.hospital.eqparts.agent.AgentTools;
import io.hospital.eqparts.agent.EventRecord;
import io.hospital.eqparts.agent.SubmitOutcome;
import io.hospital.eqparts.agent.ToolResult;
import io.hospital.eqparts.agent.TurnContext;
import io.hospital.eqparts.audit.InMemoryThreadRepository;
import io.hospital.eqparts.binding.SubmitGateEvaluator.ItemConfirmation;
import io.hospital.eqparts.domain.AgentMode;
import io.hospital.eqparts.domain.ConfirmState;
import io.hospital.eqparts.domain.DemandRequest;
import io.hospital.eqparts.domain.DispatchDraft;
import io.hospital.eqparts.domain.ThreadStatus;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 草稿版本链 + 确认撤回验收（Task 27，agent v4）：三类边界用例
 * （确认后撤回 / 撤回后重新起草 / 撤回后再递交）+ 撤回路径外发计数 0 +
 * 版本链保留全部历史与每版确认痕迹 + 事件账 append-only 旧版本不被改写。
 */
class DraftVersionChainTest {

    private static final String THREAD = "TH-VER";

    private static DemandRequest request(int qty) {
        return new DemandRequest("WO-EXAMPLE-001", "EQ-EXAMPLE-001", "SN-EXAMPLE-001",
                "BS-200", "A", "2026-11-01",
                List.of(new DemandRequest.DemandItem("0088005", qty)));
    }

    private static AgentLoop loop(InMemoryThreadRepository repo, AtomicInteger submitCalls) {
        return new AgentLoop(AgentTools.standard(
                args -> ToolResult.ok(Map.of(
                        "assetNo", "EQ-EXAMPLE-001", "model", "BS-200", "suffix", "A",
                        "serialNo", "SN-EXAMPLE-001", "warrantyFrom", "2026-01-01",
                        "warrantyTo", "2026-12-31", "vendor", "示例医疗",
                        "contractNo", "HT-EXAMPLE-001")),
                args -> ToolResult.ok(Map.of("sku", args.get("sku"), "onHand", 2, "reserved", 1,
                        "inTransitEta", "", "location", "城东库·A区·1号架")),
                args -> ToolResult.ok(Map.of()),
                args -> ToolResult.ok(List.of()),
                args -> {
                    submitCalls.incrementAndGet();
                    return ToolResult.ok(Map.of("receiptNo", "RCPT-VER-1"));
                },
                args -> ToolResult.ok(Map.of())), repo);
    }

    private static InMemoryThreadRepository freshThread() {
        InMemoryThreadRepository repo = new InMemoryThreadRepository();
        repo.createThread(THREAD, "WO-EXAMPLE-001", "EQ-EXAMPLE-001", AgentMode.PLAN);
        return repo;
    }

    @Test
    @DisplayName("边界 1/3 确认后撤回：作废当前版本 + 外发计数 0 + 确认痕迹保留在事件账")
    void withdrawAfterConfirmation() {
        InMemoryThreadRepository repo = freshThread();
        AtomicInteger submitCalls = new AtomicInteger();
        AgentLoop agent = loop(repo, submitCalls);

        DispatchDraft v1 = agent.runTurn(THREAD, new TurnContext(request(1), "W1"));
        assertEquals(1, v1.summary().total());

        // 工程师逐条勾选（留痕：谁 / 何时 / 确认了哪几条）。
        repo.appendEvent(THREAD, "ITEM_CONFIRMED", "张工 于 2026-12-20 12:00 确认条目 0088005");
        // 撤回（确认记录清理回调模拟 AppContext.confirmations.remove）。
        final boolean[] cleared = {false};
        AgentLoop.WithdrawResult result = agent.withdraw(THREAD, "张工", "库管说这个件不对",
                () -> cleared[0] = true);

        assertAll(
                () -> assertTrue(result.withdrawn()),
                () -> assertEquals(0, result.externalCalls(), "撤回路径出站写回调用计数为 0"),
                () -> assertEquals(0, submitCalls.get(), "撤回不触达写回工具"),
                () -> assertEquals(ThreadStatus.DRAFTED, repo.loadThread(THREAD).status(),
                        "撤回后回到已出草稿态"),
                () -> assertTrue(cleared[0], "确认记录被清理（痕迹在事件账）"),
                () -> assertTrue(result.reason().contains("v1"), result.reason()));

        // 版本链：v1 已作废但保留；确认痕迹事件不被改写。
        List<io.hospital.eqparts.audit.ThreadRepository.DraftVersion> versions =
                repo.listDraftVersions(THREAD);
        assertAll(
                () -> assertEquals(1, versions.size()),
                () -> assertTrue(versions.get(0).invalidated(), "v1 标记作废"),
                () -> assertNotNull(versions.get(0).draftJson(), "作废版本内容保留"),
                () -> assertTrue(repo.events(THREAD).stream()
                        .anyMatch(e -> e.type().equals("ITEM_CONFIRMED")
                                && e.payload().contains("张工")), "确认痕迹（谁/何时/哪几条）保留"),
                () -> assertTrue(repo.events(THREAD).stream()
                        .anyMatch(e -> e.type().equals("WITHDRAWN")
                                && e.payload().contains("库管说这个件不对")), "撤回原因留痕"),
                () -> assertTrue(repo.events(THREAD).stream()
                        .anyMatch(e -> e.type().equals("DRAFT_VERSION_INVALIDATED"))));
    }

    @Test
    @DisplayName("边界 2/3 撤回后重新起草：生成 v2，版本链保留 v1+v2，条目差异可对比")
    void redraftAfterWithdraw() {
        InMemoryThreadRepository repo = freshThread();
        AtomicInteger submitCalls = new AtomicInteger();
        AgentLoop agent = loop(repo, submitCalls);

        agent.runTurn(THREAD, new TurnContext(request(1), "W1"));
        agent.withdraw(THREAD, "张工", "数量勾错了", null);

        // 重新起草：数量改成 2。
        DispatchDraft v2 = agent.redraft(THREAD, new TurnContext(request(2), "W1"), "张工");
        assertAll(
                () -> assertEquals(ThreadStatus.AWAITING_CONFIRMATION, repo.loadThread(THREAD).status()),
                () -> assertEquals(2, repo.listDraftVersions(THREAD).size(), "版本链 v1 + v2"),
                () -> assertTrue(repo.listDraftVersions(THREAD).get(0).invalidated()),
                () -> assertFalse(repo.listDraftVersions(THREAD).get(1).invalidated()),
                () -> assertEquals(2, v2.conclusions().get(0).demandQty()));

        // 版本对比：v1（qty 1）vs v2（qty 2）→ 需求差异。
        List<String> diffs = agent.compareVersions(THREAD, 1, 2);
        assertAll(
                () -> assertFalse(diffs.isEmpty()),
                () -> assertTrue(diffs.stream().anyMatch(d -> d.contains("需求 1 → 2")),
                        diffs.toString()));

        // 旧版本内容未被改写：v1 的草稿 JSON 仍是第一次落盘的内容（qty 1）。
        String v1Json = repo.loadDraftVersion(THREAD, 1).draftJson();
        assertTrue(v1Json.contains("\"demandQty\":1"), "v1 历史内容不被改写：" + v1Json.substring(0, 80));
        assertTrue(repo.events(THREAD).stream()
                .anyMatch(e -> e.type().equals("REDRAFTED") && e.payload().contains("v2")));
    }

    @Test
    @DisplayName("边界 3/3 撤回后再递交：v2 确认 → 递交拿回执；被撤回的 v1 从未外发")
    void resubmitAfterWithdraw() {
        InMemoryThreadRepository repo = freshThread();
        AtomicInteger submitCalls = new AtomicInteger();
        AgentLoop agent = loop(repo, submitCalls);

        agent.runTurn(THREAD, new TurnContext(request(1), "W1"));
        agent.withdraw(THREAD, "张工", "件号不对", null);
        agent.redraft(THREAD, new TurnContext(request(1), "W1"), "张工");
        assertEquals(0, submitCalls.get(), "撤回与重新起草全程外发 0 次");

        repo.setMode(THREAD, AgentMode.EDIT);
        SubmitOutcome outcome = agent.resume(THREAD,
                List.of(new ItemConfirmation("0088005", ConfirmState.CONFIRMED, false,
                        "张工", "2026-12-20 12:30")),
                "张工");
        assertAll(
                () -> assertTrue(outcome.submitted()),
                () -> assertEquals("RCPT-VER-1", outcome.receiptNo()),
                () -> assertEquals(1, submitCalls.get(), "递交只发生一次（v1 从未外发）"),
                () -> assertEquals(ThreadStatus.COMPLETED, repo.loadThread(THREAD).status()),
                () -> assertEquals(2, repo.listDraftVersions(THREAD).size(),
                        "版本链完整保留 v1（作废）+ v2（已递交）"));
    }

    @Test
    @DisplayName("提交之后不可撤回：WITHDRAW_REJECTED 留痕，状态不变")
    void withdrawRejectedAfterSubmit() {
        InMemoryThreadRepository repo = freshThread();
        AtomicInteger submitCalls = new AtomicInteger();
        AgentLoop agent = loop(repo, submitCalls);

        agent.runTurn(THREAD, new TurnContext(request(1), "W1"));
        repo.setMode(THREAD, AgentMode.EDIT);
        agent.resume(THREAD,
                List.of(new ItemConfirmation("0088005", ConfirmState.CONFIRMED, false,
                        "张工", "2026-12-20 12:30")),
                "张工");
        assertEquals(ThreadStatus.COMPLETED, repo.loadThread(THREAD).status());

        AgentLoop.WithdrawResult result = agent.withdraw(THREAD, "张工", "想撤回", null);
        assertAll(
                () -> assertFalse(result.withdrawn()),
                () -> assertTrue(result.reason().contains("不可撤回"), result.reason()),
                () -> assertEquals(0, result.externalCalls()),
                () -> assertEquals(ThreadStatus.COMPLETED, repo.loadThread(THREAD).status(),
                        "拒绝撤回不改变状态"),
                () -> assertTrue(repo.events(THREAD).stream()
                        .anyMatch(e -> e.type().equals("WITHDRAW_REJECTED"))));
    }

    @Test
    @DisplayName("事件账 append-only：版本动作按 seq 留痕，历史不被改写")
    void eventLedgerAppendOnly() {
        InMemoryThreadRepository repo = freshThread();
        AtomicInteger submitCalls = new AtomicInteger();
        AgentLoop agent = loop(repo, submitCalls);

        agent.runTurn(THREAD, new TurnContext(request(1), "W1"));
        long seqAfterV1 = repo.events(THREAD).stream().mapToLong(EventRecord::seq).max().orElseThrow();
        agent.withdraw(THREAD, "张工", "撤回", null);
        agent.redraft(THREAD, new TurnContext(request(1), "W1"), "张工");

        List<EventRecord> events = repo.events(THREAD);
        // seq 严格升序（append-only）。
        for (int i = 1; i < events.size(); i++) {
            assertTrue(events.get(i).seq() > events.get(i - 1).seq(), "seq 必须升序");
        }
        // v1 落盘事件仍在（历史不被改写）。
        assertTrue(events.stream().anyMatch(e -> e.type().equals("DRAFT_VERSION_SAVED")
                && e.payload().contains("v1")), "v1 版本事件保留");
        assertTrue(events.stream().anyMatch(e -> e.type().equals("DRAFT_VERSION_INVALIDATED")),
                "作废事件留痕");
        assertTrue(seqAfterV1 < events.stream().mapToLong(EventRecord::seq).max().orElseThrow());
    }
}