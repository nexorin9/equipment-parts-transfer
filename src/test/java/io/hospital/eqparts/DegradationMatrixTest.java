package io.hospital.eqparts;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.hospital.eqparts.adapters.HttpProblem;
import io.hospital.eqparts.adapters.ProblemSlugs;
import io.hospital.eqparts.agent.AgentFatalException;
import io.hospital.eqparts.agent.AgentLoop;
import io.hospital.eqparts.agent.AgentTools;
import io.hospital.eqparts.agent.DegradationMatrix;
import io.hospital.eqparts.agent.FailureClass;
import io.hospital.eqparts.agent.FailureClassifier;
import io.hospital.eqparts.agent.ToolResult;
import io.hospital.eqparts.agent.TurnContext;
import io.hospital.eqparts.audit.InMemoryThreadRepository;
import io.hospital.eqparts.binding.BatchEvaluator;
import io.hospital.eqparts.binding.BatchEvaluator.BatchItem;
import io.hospital.eqparts.domain.AgentMode;
import io.hospital.eqparts.domain.Conclusion;
import io.hospital.eqparts.domain.DemandRequest;
import io.hospital.eqparts.domain.DispatchDraft;
import io.hospital.eqparts.domain.PartsSnapshot;
import io.hospital.eqparts.domain.ReasonCode;
import io.hospital.eqparts.domain.SourceRef;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 工具失败三级分类 + 降级矩阵验收（Task 26，agent v3）：
 * 三级各有独立用例 + 重试次数上限断言 + 矩阵落盘可改而不必改代码 +
 * FATAL 整轮停止不吞错误 + PARTIAL 批量保留成功条目失败单列。
 */
class DegradationMatrixTest {

    private static final String THREAD = "TH-DEGRADE";

    private static DemandRequest request() {
        return new DemandRequest("WO-EXAMPLE-001", "EQ-EXAMPLE-001", "SN-EXAMPLE-001",
                "BS-200", "A", "2026-11-01",
                List.of(new DemandRequest.DemandItem("0088005", 1),
                        new DemandRequest.DemandItem("0088006", 1)));
    }

    private static ToolResult assetOk() {
        return ToolResult.ok(Map.of(
                "assetNo", "EQ-EXAMPLE-001", "model", "BS-200", "suffix", "A",
                "serialNo", "SN-EXAMPLE-001", "warrantyFrom", "2026-01-01",
                "warrantyTo", "2026-12-31", "vendor", "示例医疗",
                "contractNo", "HT-EXAMPLE-001"));
    }

    private static ToolResult partsOk(String sku) {
        return ToolResult.ok(Map.of("sku", sku, "onHand", 2, "reserved", 1,
                "inTransitEta", "", "location", "城东库·A区·1号架"));
    }

    @Test
    @DisplayName("失败分级器：slug 映射三级；通用异常默认 RECOVERABLE")
    void classifierMapsSlugs() {
        assertAll(
                () -> assertEquals(FailureClass.RECOVERABLE,
                        FailureClassifier.classifySlug(ProblemSlugs.SOURCE_TIMEOUT)),
                () -> assertEquals(FailureClass.RECOVERABLE,
                        FailureClassifier.classifySlug(ProblemSlugs.SOURCE_UNAVAILABLE)),
                () -> assertEquals(FailureClass.RECOVERABLE,
                        FailureClassifier.classifySlug(ProblemSlugs.HTTP_RATE_LIMITED)),
                () -> assertEquals(FailureClass.FATAL,
                        FailureClassifier.classifySlug(ProblemSlugs.SOURCE_UNAUTHORIZED)),
                () -> assertEquals(FailureClass.FATAL,
                        FailureClassifier.classifySlug(ProblemSlugs.SOURCE_MISSING_COLUMN)),
                () -> assertEquals(FailureClass.FATAL,
                        FailureClassifier.classifySlug(ProblemSlugs.SOURCE_CORRUPT)),
                () -> assertEquals(FailureClass.FATAL,
                        FailureClassifier.classifySlug(ProblemSlugs.SOURCE_NOT_FOUND)),
                () -> assertEquals(FailureClass.RECOVERABLE,
                        FailureClassifier.classify(ToolResult.failed("IllegalStateException: 连接超时"))),
                () -> assertEquals(FailureClass.RECOVERABLE,
                        FailureClassifier.classify(ToolResult.failed(
                                HttpProblem.of(ProblemSlugs.SOURCE_TIMEOUT, "超时", "d", "h")))),
                () -> assertEquals(FailureClass.FATAL,
                        FailureClassifier.classify(ToolResult.failed(
                                HttpProblem.of(ProblemSlugs.SOURCE_UNAUTHORIZED, "凭据无效", "d", "h")))));
    }

    @Test
    @DisplayName("RECOVERABLE 用例：超时重试 ≤2 次（计数断言），仍失败标「未取到」不编造")
    void recoverableRetriesBoundedThenMarksNotFetched() {
        java.util.concurrent.ConcurrentHashMap<String, AtomicInteger> attemptsBySku =
                new java.util.concurrent.ConcurrentHashMap<>();
        var catalog = AgentTools.standard(
                args -> assetOk(),
                args -> {
                    String sku = (String) args.get("sku");
                    attemptsBySku.computeIfAbsent(sku, k -> new AtomicInteger()).incrementAndGet();
                    if ("0088006".equals(sku)) {
                        throw HttpProblem.of(ProblemSlugs.SOURCE_TIMEOUT,
                                "库存接口超时", "5 秒内没有响应", "请稍后重试");
                    }
                    return partsOk(sku);
                },
                args -> ToolResult.ok(Map.of()),
                args -> ToolResult.ok(List.of()),
                args -> ToolResult.ok(Map.of("receiptNo", "R")),
                args -> ToolResult.ok(Map.of()));

        InMemoryThreadRepository repo = new InMemoryThreadRepository();
        repo.createThread(THREAD, "WO-EXAMPLE-001", "EQ-EXAMPLE-001", AgentMode.PLAN);
        DispatchDraft draft = new AgentLoop(catalog, repo).runTurn(THREAD,
                new TurnContext(request(), "W1"));

        // 0088005 一次成功；0088006 首次 + 重试 2 次 = 3 次调用（上限断言）。
        assertEquals(1, attemptsBySku.get("0088005").get(), "好件一次取数成功");
        assertEquals(3, attemptsBySku.get("0088006").get(),
                "超时用例重试次数 ≤ 矩阵上限 2（首次+2 重试=3 次调用）");
        Conclusion ok = draft.conclusions().stream()
                .filter(c -> c.sku().equals("0088005")).findFirst().orElseThrow();
        Conclusion failed = draft.conclusions().stream()
                .filter(c -> c.sku().equals("0088006")).findFirst().orElseThrow();
        assertAll(
                () -> assertEquals(io.hospital.eqparts.domain.Verdict.ACCEPT, ok.verdict(),
                        "好件照常判定"),
                () -> assertEquals(io.hospital.eqparts.domain.Verdict.UNRESOLVED, failed.verdict()),
                () -> assertEquals(ReasonCode.NOT_FETCHED, failed.reason()),
                () -> assertTrue(failed.detail().contains("未取到"), failed.detail()),
                () -> assertTrue(repo.events(THREAD).stream()
                        .anyMatch(e -> e.type().equals("TOOL_RETRY")), "重试留痕"),
                () -> assertTrue(repo.events(THREAD).stream()
                        .anyMatch(e -> e.type().equals("TOOL_EXHAUSTED")
                                && e.payload().contains("绝不编造数值")), "耗尽留痕"));
    }

    @Test
    @DisplayName("FATAL 用例：401 凭据无效 → 整轮停止并输出可读原因，错误不吞掉")
    void fatalStopsRoundWithReadableReason() {
        var catalog = AgentTools.standard(
                args -> {
                    throw HttpProblem.of(ProblemSlugs.SOURCE_UNAUTHORIZED,
                            "资产接口拒绝访问（401）", "凭据无效或过期",
                            "请信息科核对 TOKEN 环境变量是否仍有效");
                },
                args -> partsOk((String) args.get("sku")),
                args -> ToolResult.ok(Map.of()),
                args -> ToolResult.ok(List.of()),
                args -> ToolResult.ok(Map.of("receiptNo", "R")),
                args -> ToolResult.ok(Map.of()));

        InMemoryThreadRepository repo = new InMemoryThreadRepository();
        repo.createThread(THREAD, "WO-EXAMPLE-001", "EQ-EXAMPLE-001", AgentMode.PLAN);
        AgentFatalException ex = assertThrows(AgentFatalException.class,
                () -> new AgentLoop(catalog, repo).runTurn(THREAD,
                        new TurnContext(request(), "W1")));
        assertAll(
                () -> assertEquals(FailureClass.FATAL, ex.failureClass()),
                () -> assertTrue(ex.getMessage().contains("凭据无效或过期"),
                        "可读原因要点名凭据问题：" + ex.getMessage()),
                () -> assertTrue(ex.getMessage().contains("信息科"), "要指向下一步找谁"),
                () -> assertTrue(repo.events(THREAD).stream()
                        .anyMatch(e -> e.type().equals("ROUND_FATAL")), "整轮停止留痕"),
                () -> assertFalse(repo.events(THREAD).stream()
                        .anyMatch(e -> e.type().equals("DRAFT_SAVED")), "FATAL 轮不产出草稿"));
    }

    @Test
    @DisplayName("PARTIAL 用例：批量部分成功 → 保留成功条目，失败条目单列各带原因与分级")
    void partialKeepsSuccessesAndListsFailures() {
        List<BatchItem> batch = List.of(
                new BatchItem("B1", "WO-1", "EQ-1", "SN-1", "BS-200", "A", "2026-11-01", "W1",
                        List.of(new DemandRequest.DemandItem("0088005", 1))),
                new BatchItem("B2", "WO-2", "EQ-2", "SN-2", "BS-200", "A", "2026-11-01", "W1",
                        List.of(new DemandRequest.DemandItem("0088006", 1))),
                new BatchItem("B3", "WO-3", "EQ-3", "SN-3", "BS-200", "A", "2026-11-01", "W1",
                        List.of(new DemandRequest.DemandItem("0088007", 1))));
        BatchEvaluator.BatchDataLoader loader = item -> {
            if (item.assetNo().equals("EQ-2")) {
                throw new BatchEvaluator.BatchLoadException(item.itemId(), "库存接口超时");
            }
            return List.of(new PartsSnapshot(item.woNo(), item.assetNo(), item.model(),
                    item.suffix(), item.serialNo(), item.items().get(0).sku(),
                    2, 1, "", "城东库", "2026-01-01", "2026-12-31", "示例医疗", "HT-1",
                    SourceRef.fileCell("batch.xlsx", null, 3, "备件料号",
                            item.items().get(0).sku())));
        };

        BatchEvaluator.BatchReport report = BatchEvaluator.evaluate(batch, loader);
        BatchEvaluator.ItemSummary failedItem = report.items().get(1);
        BatchEvaluator.ItemSummary okItem = report.items().get(0);
        assertAll(
                () -> assertEquals(2, report.takeNow(), "成功条目保留"),
                () -> assertEquals(1, report.manualPending(), "失败条目单列"),
                () -> assertEquals(FailureClass.PARTIAL, failedItem.failureClass(),
                        "批量单件失败 = PARTIAL 分级"),
                () -> assertTrue(failedItem.failureReason().contains("库存接口超时"),
                        failedItem.failureReason()),
                () -> assertEquals(0, failedItem.conclusions().size(), "失败件不产出假结论"),
                () -> assertEquals(io.hospital.eqparts.domain.Verdict.ACCEPT,
                        okItem.conclusions().get(0).verdict()));
        String json = BatchEvaluator.exportJson(report);
        assertTrue(json.contains("\"failureClass\": \"PARTIAL\""), "导出带分级");
    }

    @Test
    @DisplayName("降级矩阵落盘为配置：config/degradation-matrix.json 可改而不必改代码")
    void matrixIsConfigurable() throws Exception {
        Path config = Path.of(DegradationMatrix.DEFAULT_CONFIG_PATH);
        assertTrue(Files.exists(config), "降级矩阵必须落盘：" + config.toAbsolutePath());
        var node = new ObjectMapper().readTree(
                Files.readString(config, StandardCharsets.UTF_8));
        assertAll(
                () -> assertEquals(2, node.get("RECOVERABLE").get("maxRetries").asInt()),
                () -> assertEquals(0, node.get("FATAL").get("maxRetries").asInt()),
                () -> assertTrue(node.get("FATAL").get("finalAction").asText().contains("整轮停止")),
                () -> assertTrue(node.get("PARTIAL").get("finalAction").asText().contains("单列")));

        // 改配置不改代码：临时矩阵把 RECOVERABLE 上限改成 1 → 行为跟随配置。
        Path tempMatrix = Files.createTempFile("matrix-", ".json");
        Files.writeString(tempMatrix, """
                {"spec":"degradation-matrix/v1",
                 "RECOVERABLE":{"maxRetries":1,"actions":["backoff-retry"],
                   "finalAction":"标未取到"},
                 "FATAL":{"maxRetries":0,"actions":["stop-round"],"finalAction":"整轮停止"},
                 "PARTIAL":{"maxRetries":0,"actions":["keep-success"],"finalAction":"单列"}}
                """, StandardCharsets.UTF_8);
        DegradationMatrix custom = DegradationMatrix.load(tempMatrix);
        assertEquals(1, custom.maxRetries(FailureClass.RECOVERABLE));

        AtomicInteger attempts = new AtomicInteger();
        var catalog = AgentTools.standard(
                args -> assetOk(),
                args -> {
                    attempts.incrementAndGet();
                    throw HttpProblem.of(ProblemSlugs.SOURCE_TIMEOUT, "超时", "d", "h");
                },
                args -> ToolResult.ok(Map.of()),
                args -> ToolResult.ok(List.of()),
                args -> ToolResult.ok(Map.of("receiptNo", "R")),
                args -> ToolResult.ok(Map.of()));
        InMemoryThreadRepository repo = new InMemoryThreadRepository();
        repo.createThread(THREAD, "WO-EXAMPLE-001", "EQ-EXAMPLE-001", AgentMode.PLAN);
        DispatchDraft draft = new AgentLoop(catalog, repo, custom).runTurn(THREAD,
                new TurnContext(request(), "W1"));
        // 两个件号都超时：每件 首次+1 重试 = 2 次；共 4 次（上限=1 生效）。
        assertEquals(4, attempts.get(), "重试上限跟随配置（1）而非默认（2）");
        assertEquals(2, draft.summary().unresolved());
        Files.deleteIfExists(tempMatrix);
    }

    @Test
    @DisplayName("默认矩阵三级齐全：每级有动作清单与最终动作")
    void defaultMatrixHasAllLevels() {
        DegradationMatrix matrix = DegradationMatrix.defaults();
        for (FailureClass level : FailureClass.values()) {
            DegradationMatrix.LevelConfig cfg = matrix.forClass(level);
            assertAll(
                    () -> assertNotNull(cfg, level + " 缺配置"),
                    () -> assertFalse(cfg.actions().isEmpty(), level + " 缺动作清单"),
                    () -> assertFalse(cfg.finalAction().isBlank(), level + " 缺最终动作"));
        }
        assertEquals(2, matrix.maxRetries(FailureClass.RECOVERABLE));
        assertEquals(0, matrix.maxRetries(FailureClass.FATAL));
        assertEquals(0, matrix.maxRetries(FailureClass.PARTIAL));
    }
}