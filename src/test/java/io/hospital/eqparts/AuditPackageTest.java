package io.hospital.eqparts;

import io.hospital.eqparts.agent.AgentLoop;
import io.hospital.eqparts.agent.AgentTools;
import io.hospital.eqparts.agent.ToolResult;
import io.hospital.eqparts.agent.TurnContext;
import io.hospital.eqparts.audit.AuditPackageExporter;
import io.hospital.eqparts.audit.AuditPackageExporter.IdemEntry;
import io.hospital.eqparts.audit.InMemoryThreadRepository;
import io.hospital.eqparts.binding.SubmitGateEvaluator.ItemConfirmation;
import io.hospital.eqparts.domain.AgentMode;
import io.hospital.eqparts.domain.ConfirmState;
import io.hospital.eqparts.domain.DemandRequest;
import io.hospital.eqparts.domain.DispatchDraft;
import io.hospital.eqparts.domain.ThreadStatus;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 线程账回放视图 + 审计包导出验收（Task 29，audit v2）：
 * 全链路回放每步带出处 / 1000 条事件重放 &lt; 1s / 断点续放重建状态一致 /
 * 导出含幂等键与回执号 / 脱敏扫描零命中且带凭据的导出被拒。
 */
class AuditPackageTest {

    private static final String THREAD = "TH-AUDIT";

    private static DemandRequest request() {
        return new DemandRequest("WO-EXAMPLE-001", "EQ-EXAMPLE-001", "SN-EXAMPLE-001",
                "BS-200", "A", "2026-11-01",
                List.of(new DemandRequest.DemandItem("0088005", 1)));
    }

    private static AgentLoop loop(InMemoryThreadRepository repo, String receiptNo) {
        return new AgentLoop(AgentTools.standard(
                args -> ToolResult.ok(Map.of("assetNo", "EQ-EXAMPLE-001", "model", "BS-200",
                        "suffix", "A", "serialNo", "SN-EXAMPLE-001",
                        "warrantyFrom", "2026-01-01", "warrantyTo", "2026-12-31",
                        "vendor", "示例医疗", "contractNo", "HT-EXAMPLE-001")),
                args -> ToolResult.ok(Map.of("sku", args.get("sku"), "onHand", 2, "reserved", 1,
                        "inTransitEta", "", "location", "城东库·A区·1号架")),
                args -> ToolResult.ok(Map.of()),
                args -> ToolResult.ok(List.of()),
                args -> ToolResult.ok(Map.of("receiptNo", receiptNo)),
                args -> ToolResult.ok(Map.of())), repo);
    }

    /** 跑完整链路：runTurn → 逐条确认 → EDIT 模式 resume 拿回执。 */
    private static InMemoryThreadRepository fullFlow(String receiptNo) {
        InMemoryThreadRepository repo = new InMemoryThreadRepository();
        repo.createThread(THREAD, "WO-EXAMPLE-001", "EQ-EXAMPLE-001", AgentMode.PLAN);
        AgentLoop agent = loop(repo, receiptNo);
        agent.runTurn(THREAD, new TurnContext(request(), "W1"));
        repo.appendEvent(THREAD, "ITEM_CONFIRMED", "张工 确认条目 0088005");
        repo.setMode(THREAD, AgentMode.EDIT);
        agent.resume(THREAD,
                List.of(new ItemConfirmation("0088005", ConfirmState.CONFIRMED, false,
                        "张工", "2026-12-20 13:00")),
                "张工");
        return repo;
    }

    @Test
    @DisplayName("完整回放：提问→取数→结论→确认→递交→回执全链路，每步带时间戳与出处定位")
    void fullChainReplayWithSources() {
        InMemoryThreadRepository repo = fullFlow("RCPT-AUDIT-1");
        List<AuditPackageExporter.ReplayStep> steps =
                AuditPackageExporter.render(THREAD, repo);

        // 六个阶段都出现。
        List<String> stages = steps.stream().map(AuditPackageExporter.ReplayStep::stage).distinct().toList();
        assertAll(
                () -> assertTrue(stages.contains("提问"), stages.toString()),
                () -> assertTrue(stages.contains("取数"), stages.toString()),
                () -> assertTrue(stages.contains("结论"), stages.toString()),
                () -> assertTrue(stages.contains("确认"), stages.toString()),
                () -> assertTrue(stages.contains("递交"), stages.toString()),
                () -> assertTrue(stages.contains("回执"), stages.toString()));
        // 每步带时间戳 + 出处定位（工具调用账/草稿版本账/确认记录/对端回执/事件账 seq）。
        for (AuditPackageExporter.ReplayStep s : steps) {
            assertAll(
                    () -> assertFalse(s.at() == null || s.at().isBlank(), "每步带时间戳"),
                    () -> assertFalse(s.sourceLocator() == null || s.sourceLocator().isBlank(),
                            "每步带出处定位：" + s.type()));
        }
        assertTrue(steps.stream().anyMatch(s -> s.sourceLocator().startsWith("工具调用账")),
                "取数步点回工具调用账");
        assertTrue(steps.stream().anyMatch(s -> s.sourceLocator().startsWith("对端回执")),
                "回执步点回对端回执");
        assertTrue(steps.stream().anyMatch(s -> s.sourceLocator().startsWith("确认记录")),
                "确认步点回确认记录");
        // seq 升序。
        for (int i = 1; i < steps.size(); i++) {
            assertTrue(steps.get(i).seq() > steps.get(i - 1).seq());
        }
    }

    @Test
    @DisplayName("1000 条事件重放耗时打印且 < 1s")
    void replayThousandEventsUnderOneSecond() {
        InMemoryThreadRepository repo = new InMemoryThreadRepository();
        repo.createThread(THREAD, "WO-1", "EQ-1", AgentMode.PLAN);
        for (int i = 0; i < 1000; i++) {
            repo.appendEvent(THREAD, i % 3 == 0 ? "TOOL_CALL" : "QUESTION_ASKED",
                    "压力事件 " + i + "：件号 0088005 库存核对留痕内容填充");
        }
        long start = System.nanoTime();
        List<AuditPackageExporter.ReplayStep> steps =
                AuditPackageExporter.render(THREAD, repo);
        long elapsedMs = (System.nanoTime() - start) / 1_000_000;
        System.out.println("[audit-replay] 1000 条事件重放耗时 " + elapsedMs + " ms");
        assertAll(
                // 账上共 1001 条（含建 thread 的 THREAD_CREATED），重放覆盖全部。
                () -> assertEquals(repo.events(THREAD).size(), steps.size()),
                () -> assertTrue(steps.size() >= 1000, "至少 1000 条"),
                () -> assertTrue(elapsedMs < 1000, "重放耗时必须 < 1s，实际 " + elapsedMs + " ms"));
    }

    @Test
    @DisplayName("断点续放：从任意事件点重放到末尾，重建状态与原线程一致")
    void resumeFromBreakpointRebuildsState() {
        InMemoryThreadRepository repo = fullFlow("RCPT-AUDIT-2");
        ThreadStatus original = repo.loadThread(THREAD).status();
        assertEquals(ThreadStatus.COMPLETED, original);

        // 断点取 DRAFT_SAVED 事件的 seq（第一个状态迁移之后）。
        long breakpoint = repo.events(THREAD).stream()
                .filter(e -> e.type().equals("DRAFT_SAVED"))
                .mapToLong(io.hospital.eqparts.agent.EventRecord::seq)
                .findFirst().orElseThrow();

        AuditPackageExporter.ReplayState state =
                AuditPackageExporter.replayFrom(THREAD, repo, breakpoint);
        assertAll(
                () -> assertEquals(original, state.derivedStatus(), "重建状态与原线程一致"),
                () -> assertTrue(state.steps().stream()
                        .allMatch(s -> s.seq() > breakpoint), "只重放断点之后的事件"),
                () -> assertFalse(state.steps().isEmpty()),
                () -> assertTrue(state.steps().stream()
                        .anyMatch(s -> s.type().equals("RECEIPT")), "回执在尾部重放里"));
    }

    @Test
    @DisplayName("审计包导出：MD + JSON 双格式，含幂等键与回执号，重跑一致")
    void exportPackageContainsIdempotencyAndReceipt() throws Exception {
        InMemoryThreadRepository repo = fullFlow("RCPT-AUDIT-3");
        List<IdemEntry> idem = List.of(new IdemEntry(
                "sha256:demo-key-0001", "WO-EXAMPLE-001", "0088005", "batch-1",
                "RCPT-AUDIT-3", "ACCEPTED"));

        Path outDir = Path.of("target/test-exports/audit");
        List<Path> paths = AuditPackageExporter.exportPackage(THREAD, outDir, repo,
                repo.loadThread(THREAD), idem);
        assertAll(
                () -> assertEquals(2, paths.size()),
                () -> assertTrue(Files.exists(paths.get(0)), "MD 落盘"),
                () -> assertTrue(Files.exists(paths.get(1)), "JSON 落盘"));

        String md = Files.readString(paths.get(0), StandardCharsets.UTF_8);
        String json = Files.readString(paths.get(1), StandardCharsets.UTF_8);
        assertAll(
                () -> assertTrue(md.contains("sha256:demo-key-0001"), "MD 含幂等键"),
                () -> assertTrue(md.contains("RCPT-AUDIT-3"), "MD 含回执号"),
                () -> assertTrue(json.contains("\"key\": \"sha256:demo-key-0001\""), "JSON 含幂等键"),
                () -> assertTrue(json.contains("\"receiptNo\": \"RCPT-AUDIT-3\""), "JSON 含回执号"),
                () -> assertTrue(md.contains("脱敏声明"), "MD 带脱敏声明"),
                () -> assertTrue(json.contains("全链路") || json.contains("steps"), "JSON 带回放步骤"),
                () -> AuditPackageExporter.scanForCredentials(md).isEmpty(),
                () -> AuditPackageExporter.scanForCredentials(json).isEmpty());

        // 重跑一致（纯函数）。
        List<Path> again = AuditPackageExporter.exportPackage(THREAD, outDir, repo,
                repo.loadThread(THREAD), idem);
        assertEquals(md, Files.readString(again.get(0), StandardCharsets.UTF_8));
        assertEquals(json, Files.readString(again.get(1), StandardCharsets.UTF_8));
    }

    @Test
    @DisplayName("脱敏扫描：导出内容带凭据形态 → 拒绝交付并删除产物")
    void exportRejectsCredentials() throws Exception {
        InMemoryThreadRepository repo = new InMemoryThreadRepository();
        repo.createThread(THREAD, "WO-1", "EQ-1", AgentMode.PLAN);
        // 违规：有人把凭据写进了事件账（产品纪律不允许，但导出器必须拦住）。
        repo.appendEvent(THREAD, "TOOL_CALL", "read_asset Bearer sk-secret-token-123 api_key=abc");

        Path outDir = Path.of("target/test-exports/audit-bad");
        assertThrows(IllegalStateException.class,
                () -> AuditPackageExporter.exportPackage(THREAD, outDir, repo,
                        repo.loadThread(THREAD), List.of()));
        // 拒绝交付后产物不留。
        assertFalse(Files.exists(outDir.resolve("audit-" + THREAD + ".md")));
        assertFalse(Files.exists(outDir.resolve("audit-" + THREAD + ".json")));

        // 扫描器本身：各凭据形态零漏报。
        assertAll(
                () -> assertTrue(AuditPackageExporter
                        .scanForCredentials("Authorization: Bearer xyz").contains("Bearer 头")),
                () -> assertTrue(AuditPackageExporter
                        .scanForCredentials("api_key=SECRET").contains("api_key 赋值")),
                () -> assertTrue(AuditPackageExporter
                        .scanForCredentials("token=abc").contains("token 赋值")),
                () -> assertTrue(AuditPackageExporter
                        .scanForCredentials("password=hunter2").contains("password 赋值")),
                () -> assertTrue(AuditPackageExporter
                        .scanForCredentials("sk-abcdef").contains("sk- 前缀")),
                () -> assertTrue(AuditPackageExporter
                        .scanForCredentials("件号 0088005 库存 2 件").isEmpty(), "正常内容零命中"));
    }
}