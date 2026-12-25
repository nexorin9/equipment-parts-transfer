package io.hospital.eqparts.agent;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.hospital.eqparts.audit.ThreadRepository;
import io.hospital.eqparts.binding.BindingEngine;
import io.hospital.eqparts.binding.SubmitGateEvaluator;
import io.hospital.eqparts.domain.Conclusion;
import io.hospital.eqparts.domain.DemandRequest;
import io.hospital.eqparts.domain.DispatchDraft;
import io.hospital.eqparts.domain.PartsSnapshot;
import io.hospital.eqparts.domain.ReasonCode;
import io.hospital.eqparts.domain.SourceRef;
import io.hospital.eqparts.domain.Verdict;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Agent 内核：单一循环 + 构造器注入（不引 Web 框架 / langchain4j）。
 *
 * <p>每轮固定四步（plan.md §4 / spec.md §10）：**规划 → 取数 → 起草 → 待确认**。
 * 三档模式是同一循环上的 profile（{@link ModeProfile}）：
 * <ul>
 *   <li>查（ASK）：只取数给结论，不起草、不落盘、不外发；</li>
 *   <li>起草（PLAN）：取数 → 草稿落本机线程账 → 挂起等逐条勾选；</li>
 *   <li>递交（EDIT）：勾选完成后从持久化状态恢复，外发写回拿回执号。</li>
 * </ul>
 *
 * <p>三条硬纪律：
 * <ol>
 *   <li>工具失败 = 一次可恢复失败：单个工具抛错不中断整轮，对应结论标「未取到」
 *       （{@link ReasonCode#NOT_FETCHED}），绝不编造数值；</li>
 *   <li>非法状态迁移：先在事件账留痕（ILLEGAL_TRANSITION），再抛
 *       {@link IllegalThreadTransitionException}；</li>
 *   <li>未经逐条确认，写回工具根本不被派发（确认闸门在前，出站计数恒 0）。</li>
 * </ol>
 */
public final class AgentLoop {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private final ToolCatalog catalog;
    private final ThreadRepository repo;
    private final DegradationMatrix degradationMatrix;

    public AgentLoop(ToolCatalog catalog, ThreadRepository repo) {
        this(catalog, repo, DegradationMatrix.load(
                java.nio.file.Path.of(DegradationMatrix.DEFAULT_CONFIG_PATH)));
    }

    /**
     * @param degradationMatrix 降级矩阵（Task 26：配置可改而不必改代码）
     */
    public AgentLoop(ToolCatalog catalog, ThreadRepository repo,
                     DegradationMatrix degradationMatrix) {
        this.catalog = catalog;
        this.repo = repo;
        this.degradationMatrix = degradationMatrix == null
                ? DegradationMatrix.defaults() : degradationMatrix;
    }

    /**
     * 带分级与重试的派发（Task 26）：
     * RECOVERABLE → 退避重试 ≤ 矩阵上限，仍失败标「未取到」绝不编造；
     * FATAL → 整轮停止并给人可读原因（错误不吞掉）；
     * rejected（越权/未知工具）原样返回可读拒绝原因。
     */
    private ToolResult dispatchWithRetry(String threadId, String name,
                                         Map<String, Object> args, ModeProfile profile) {
        ToolResult result = catalog.dispatch(name, args, profile);
        if (result.ok() || result.rejected()) {
            return result;
        }
        FailureClass level = FailureClassifier.classify(result);
        // 契约违例（Task 28）：计入降级矩阵 + 留痕，走降级路径不当结论。
        if (result.contractViolation()) {
            degradationMatrix.recordContractViolation(name);
            appendEvent(threadId, "TOOL_CONTRACT_VIOLATION",
                    name + " " + result.failureDetail() + "（计入降级矩阵，按"
                            + level.zh() + "路径降级）");
        }
        if (level == FailureClass.FATAL) {
            String reason = FailureClassifier.readableReason(result);
            appendEvent(threadId, "ROUND_FATAL",
                    level.zh() + "失败，整轮停止：" + reason);
            throw new AgentFatalException(reason, level);
        }
        int maxRetries = degradationMatrix.maxRetries(FailureClass.RECOVERABLE);
        for (int attempt = 1; attempt <= maxRetries; attempt++) {
            appendEvent(threadId, "TOOL_RETRY",
                    name + " 第 " + attempt + "/" + maxRetries + " 次退避重试（"
                            + (result.problem() != null
                                    ? result.problem().problemSlug() : "瞬时失败") + "）");
            sleepBackoff(attempt);
            result = catalog.dispatch(name, args, profile);
            if (result.ok() || result.rejected()) {
                return result;
            }
            FailureClass next = FailureClassifier.classify(result);
            if (next == FailureClass.FATAL) {
                String reason = FailureClassifier.readableReason(result);
                appendEvent(threadId, "ROUND_FATAL", level.zh() + "失败，整轮停止：" + reason);
                throw new AgentFatalException(reason, next);
            }
        }
        appendEvent(threadId, "TOOL_EXHAUSTED",
                name + " 重试 " + maxRetries + " 次仍失败，标「未取到」（绝不编造数值）");
        return result;
    }

    private void sleepBackoff(int attempt) {
        try {
            Thread.sleep(Math.min(50L * (1L << (attempt - 1)), 200));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    // ------------------------------------------------------------------
    // 一轮：规划 → 取数 → 起草 → 待确认
    // ------------------------------------------------------------------

    public DispatchDraft runTurn(String threadId, TurnContext ctx) {
        AgentThreadRecord thread = repo.loadThread(threadId);
        if (thread == null) {
            throw new IllegalArgumentException("线程不存在，先 createThread：" + threadId);
        }
        ModeProfile profile = ModeProfile.of(thread.mode());
        transition(threadId, io.hospital.eqparts.domain.ThreadStatus.IDLE,
                io.hospital.eqparts.domain.ThreadStatus.RUNNING, "TURN_STARTED",
                "工单 " + ctx.request().woNo() + " 开始一轮");

        List<Conclusion> conclusions = fetchDataAndEvaluate(threadId, ctx, profile);

        // 查模式：只给结论，不起草、不落盘（写策略 NONE）。
        if (!profile.allows(io.hospital.eqparts.domain.ToolFamily.MUTATE)) {
            appendEvent(threadId, "QUERY_ONLY",
                    "查模式返回 " + conclusions.size() + " 条结论，不起草不外发");
            transition(threadId, io.hospital.eqparts.domain.ThreadStatus.RUNNING,
                    io.hospital.eqparts.domain.ThreadStatus.IDLE, "TURN_DONE", "查模式一轮结束");
            return buildDraft(thread, ctx, conclusions, "查",
                    new DispatchDraft.SubmitGate(false, "查模式不起草、不递交", 0));
        }

        DispatchDraft draft = buildDraft(thread, ctx, conclusions, thread.mode().zh(),
                SubmitGateEvaluator.evaluate(conclusions, List.of()).toGate());

        // 起草步骤 = 一次 MUTATE 派发（save_draft），越权在派发器拦下。
        Map<String, Object> saveArgs = new LinkedHashMap<>();
        saveArgs.put("threadId", threadId);
        saveArgs.put("draftJson", toJson(draft));
        ToolResult saved = catalog.dispatch(AgentTools.SAVE_DRAFT, saveArgs, profile);
        if (saved.rejected()) {
            appendEvent(threadId, "DRAFT_REJECTED", saved.rejectionReason());
            throw new IllegalStateException("草稿派发被拒：" + saved.rejectionReason());
        }

        String draftJson = toJson(draft);
        // 草稿版本链（Task 27）：每次起草生成新版本，历史版本不覆盖。
        int version = repo.nextDraftVersion(threadId);
        repo.saveDraftVersion(threadId, version, draftJson);
        appendEvent(threadId, "DRAFT_VERSION_SAVED", "版本 v" + version + " 落盘");
        transition(threadId, io.hospital.eqparts.domain.ThreadStatus.RUNNING,
                io.hospital.eqparts.domain.ThreadStatus.DRAFTED, "DRAFT_SAVED",
                "草稿 " + draft.draftNo() + " 落盘，" + draft.summary().total() + " 条结论",
                draftJson);
        // 挂起：等工程师逐条勾选（恢复在 resume，状态由存储重建）。
        transition(threadId, io.hospital.eqparts.domain.ThreadStatus.DRAFTED,
                io.hospital.eqparts.domain.ThreadStatus.AWAITING_CONFIRMATION, "SUSPENDED",
                "挂起等逐条确认；未经勾选不产生任何外发调用", null);
        return draft;
    }

    // ------------------------------------------------------------------
    // 撤回与版本链（Task 27）：确认后、提交之前均可撤回；撤回不产生外发。
    // ------------------------------------------------------------------

    /**
     * @param withdrawn          是否撤回成功
     * @param reason             说明（成功或拒绝原因）
     * @param invalidatedVersion 被作废的版本号（无版本 = -1）
     * @param externalCalls      撤回路径的外发调用计数（恒 0 —— 闸门在前）
     */
    public record WithdrawResult(
            boolean withdrawn,
            String reason,
            int invalidatedVersion,
            int externalCalls) {
    }

    /**
     * 撤回草稿：作废当前版本 + 清掉本线程的逐条确认（痕迹已在事件账，历史不改写）
     * + 回到「已出草稿」态等待重新起草。提交之后（SUBMITTED/COMPLETED/REJECTED）不可撤回。
     *
     * @param onWithdrawn 确认记录清理回调（AppContext 接 confirmations.remove）
     */
    public WithdrawResult withdraw(String threadId, String operator, String reason,
                                   Runnable onWithdrawn) {
        AgentThreadRecord thread = repo.loadThread(threadId);
        if (thread == null) {
            throw new IllegalStateException("线程不存在：" + threadId);
        }
        io.hospital.eqparts.domain.ThreadStatus status = thread.status();
        switch (status) {
            case DRAFTED, AWAITING_CONFIRMATION, CONFIRMED -> {
                // 撤回窗口内：可以撤。
            }
            default -> {
                appendEvent(threadId, "WITHDRAW_REJECTED",
                        "当前状态「" + status.zh() + "」不可撤回（撤回只在提交之前）");
                return new WithdrawResult(false,
                        "当前状态「" + status.zh() + "」不可撤回；撤回只在提交之前", -1, 0);
            }
        }

        int version = currentVersion(threadId);
        if (version > 0) {
            repo.invalidateDraftVersion(threadId, version);
            appendEvent(threadId, "DRAFT_VERSION_INVALIDATED",
                    "版本 v" + version + " 作废 · 操作人 " + operator + " · 原因：" + reason);
        }
        appendEvent(threadId, "WITHDRAWN",
                "草稿撤回 · 操作人 " + operator + " · 原因：" + reason
                        + " · 外发调用 0 次（闸门在前，不依赖对端拒绝）");

        if (status == io.hospital.eqparts.domain.ThreadStatus.AWAITING_CONFIRMATION) {
            transition(threadId, io.hospital.eqparts.domain.ThreadStatus.AWAITING_CONFIRMATION,
                    io.hospital.eqparts.domain.ThreadStatus.DRAFTED, "WITHDRAW_TRANSITION",
                    "撤回后回到已出草稿态");
        } else if (status == io.hospital.eqparts.domain.ThreadStatus.CONFIRMED) {
            transition(threadId, io.hospital.eqparts.domain.ThreadStatus.CONFIRMED,
                    io.hospital.eqparts.domain.ThreadStatus.DRAFTED, "WITHDRAW_TRANSITION",
                    "确认后撤回回到已出草稿态");
        }
        // DRAFTED 态撤回：无需迁移，只作废版本 + 清确认。
        if (onWithdrawn != null) {
            onWithdrawn.run();
        }
        return new WithdrawResult(true, "已撤回（版本 v" + version + " 作废，等待重新起草）",
                version, 0);
    }

    /**
     * 重新起草（撤回之后）：重跑取数与判定，生成新版本 v(n+1)，回到待确认。
     * 旧版本保持作废标记留在版本链里（历史不被改写）。
     */
    public DispatchDraft redraft(String threadId, TurnContext ctx, String operator) {
        AgentThreadRecord thread = repo.loadThread(threadId);
        if (thread == null) {
            throw new IllegalStateException("线程不存在：" + threadId);
        }
        if (thread.status() != io.hospital.eqparts.domain.ThreadStatus.DRAFTED) {
            appendEvent(threadId, "REDRAFT_REJECTED",
                    "重新起草需要已出草稿态（先撤回），当前 " + thread.status().zh());
            throw new IllegalStateException(
                    "重新起草需要已出草稿态（先撤回）；当前状态 " + thread.status().zh());
        }
        ModeProfile profile = ModeProfile.of(thread.mode());
        List<Conclusion> conclusions = fetchDataAndEvaluate(threadId, ctx, profile);
        DispatchDraft draft = buildDraft(thread, ctx, conclusions, thread.mode().zh(),
                SubmitGateEvaluator.evaluate(conclusions, List.of()).toGate());
        String draftJson = toJson(draft);
        int version = repo.nextDraftVersion(threadId);
        repo.saveDraftVersion(threadId, version, draftJson);
        appendEvent(threadId, "DRAFT_VERSION_SAVED",
                "版本 v" + version + " 落盘（重新起草 · 操作人 " + operator + "）");
        repo.updateIfStatus(threadId, io.hospital.eqparts.domain.ThreadStatus.DRAFTED,
                io.hospital.eqparts.domain.ThreadStatus.AWAITING_CONFIRMATION, draftJson);
        appendEvent(threadId, "REDRAFTED",
                "重新起草 v" + version + " 完成，等待逐条确认");
        return draft;
    }

    /**
     * 版本对比（工作台查看上一版并对比条目差异）：逐件号比判定/原因/数量/保修/可用量。
     */
    public List<String> compareVersions(String threadId, int versionA, int versionB) {
        io.hospital.eqparts.audit.ThreadRepository.DraftVersion a =
                repo.loadDraftVersion(threadId, versionA);
        io.hospital.eqparts.audit.ThreadRepository.DraftVersion b =
                repo.loadDraftVersion(threadId, versionB);
        if (a == null || b == null) {
            throw new IllegalArgumentException("版本不存在：v" + versionA + " / v" + versionB);
        }
        DispatchDraft da = fromJson(a.draftJson());
        DispatchDraft db = fromJson(b.draftJson());
        Map<String, Conclusion> ma = new LinkedHashMap<>();
        Map<String, Conclusion> mb = new LinkedHashMap<>();
        for (Conclusion c : da.conclusions()) {
            ma.put(c.sku(), c);
        }
        for (Conclusion c : db.conclusions()) {
            mb.put(c.sku(), c);
        }
        List<String> diffs = new ArrayList<>();
        for (String sku : ma.keySet()) {
            if (!mb.containsKey(sku)) {
                diffs.add("移除：" + sku + "（v" + versionA + " 有，v" + versionB + " 无）");
            }
        }
        for (String sku : mb.keySet()) {
            if (!ma.containsKey(sku)) {
                diffs.add("新增：" + sku + "（v" + versionB + " 有，v" + versionA + " 无）");
            }
        }
        for (Map.Entry<String, Conclusion> e : ma.entrySet()) {
            Conclusion other = mb.get(e.getKey());
            if (other == null) {
                continue;
            }
            Conclusion c = e.getValue();
            if (c.verdict() != other.verdict()) {
                diffs.add(e.getKey() + "：判定 " + c.verdict().zh() + " → " + other.verdict().zh());
            }
            if (c.reason() != other.reason()) {
                diffs.add(e.getKey() + "：原因 " + c.reason().name() + " → " + other.reason().name());
            }
            if (c.demandQty() != other.demandQty()) {
                diffs.add(e.getKey() + "：需求 " + c.demandQty() + " → " + other.demandQty());
            }
            if (!java.util.Objects.equals(c.warrantyState(), other.warrantyState())) {
                diffs.add(e.getKey() + "：保修 " + c.warrantyState() + " → " + other.warrantyState());
            }
            if (!java.util.Objects.equals(c.availableQty(), other.availableQty())) {
                diffs.add(e.getKey() + "：可用量 " + c.availableQty() + " → " + other.availableQty());
            }
        }
        if (diffs.isEmpty()) {
            diffs.add("v" + versionA + " 与 v" + versionB + " 条目无差异");
        }
        return diffs;
    }

    private int currentVersion(String threadId) {
        var versions = repo.listDraftVersions(threadId);
        return versions.isEmpty() ? -1 : versions.get(versions.size() - 1).version();
    }

    // ------------------------------------------------------------------
    // 恢复：逐条勾选 → 闸门 → （EDIT 模式）外发写回 → 回执号
    // ------------------------------------------------------------------

    public SubmitOutcome resume(String threadId,
                                List<SubmitGateEvaluator.ItemConfirmation> confirmations,
                                String operator) {
        // 状态由存储重建 —— 进程重启后照样能从这里继续（spec.md §11 resume 语义）。
        AgentThreadRecord thread = repo.loadThread(threadId);
        if (thread == null || thread.draftJson() == null) {
            throw new IllegalStateException("线程 " + threadId + " 没有可恢复的草稿");
        }
        // 恢复只能从「待人工确认」开始；其他状态 = 非法迁移，先留痕再抛错。
        if (thread.status() != io.hospital.eqparts.domain.ThreadStatus.AWAITING_CONFIRMATION) {
            appendEvent(threadId, "ILLEGAL_TRANSITION",
                    "resume 请求，但线程处于 " + thread.status().zh() + "，不是待人工确认");
            throw new IllegalThreadTransitionException(threadId, thread.status(),
                    io.hospital.eqparts.domain.ThreadStatus.CONFIRMED);
        }
        DispatchDraft draft = fromJson(thread.draftJson());
        SubmitGateEvaluator.GateDecision gate =
                SubmitGateEvaluator.evaluate(draft.conclusions(), confirmations);
        if (!gate.open()) {
            appendEvent(threadId, "GATE_BLOCKED", gate.reason());
            return SubmitOutcome.blocked(gate.toGate());
        }

        ModeProfile profile = ModeProfile.of(thread.mode());
        // 模式检查在迁移之前：非递交模式不留半成品状态。
        if (!profile.allows(io.hospital.eqparts.domain.ToolFamily.ACT)) {
            String reason = profile.rejectionReason(AgentTools.SUBMIT_DISPATCH,
                    io.hospital.eqparts.domain.ToolFamily.ACT);
            appendEvent(threadId, "SUBMIT_BLOCKED_BY_MODE", reason);
            return SubmitOutcome.rejectedByMode(reason);
        }

        appendEvent(threadId, "CONFIRMED",
                operator + " 于 " + java.time.LocalDateTime.now()
                        + " 确认 " + confirmations.size() + " 条："
                        + confirmations.stream().map(SubmitGateEvaluator.ItemConfirmation::sku)
                        .reduce((a, b) -> a + "、" + b).orElse(""));
        transition(threadId, io.hospital.eqparts.domain.ThreadStatus.AWAITING_CONFIRMATION,
                io.hospital.eqparts.domain.ThreadStatus.CONFIRMED, "CONFIRMED_TRANSITION",
                "逐条确认完成，闸门已开");
        transition(threadId, io.hospital.eqparts.domain.ThreadStatus.CONFIRMED,
                io.hospital.eqparts.domain.ThreadStatus.SUBMITTED, "SUBMITTED",
                "开始外发写回 ITSM");

        Map<String, Object> submitArgs = new LinkedHashMap<>();
        submitArgs.put("threadId", threadId);
        submitArgs.put("woNo", draft.woNo());
        submitArgs.put("draftJson", thread.draftJson());
        submitArgs.put("operator", operator);
        ToolResult result = catalog.dispatch(AgentTools.SUBMIT_DISPATCH, submitArgs, profile);

        if (result.rejected()) {
            // 派发器二次校验拦下（理论上到不了这里）：留痕并退回待确认。
            appendEvent(threadId, "SUBMIT_REJECTED", result.rejectionReason());
            return SubmitOutcome.rejectedByMode(result.rejectionReason());
        }
        if (result.failed()) {
            appendEvent(threadId, "TOOL_FAILED", result.failureDetail());
            transition(threadId, io.hospital.eqparts.domain.ThreadStatus.SUBMITTED,
                    io.hospital.eqparts.domain.ThreadStatus.REJECTED, "SUBMIT_FAILED",
                    "写回失败，转 pending_writeback 由 Task 11 接管；本轮标记拒绝");
            return SubmitOutcome.toolFailed(result.failureDetail(), 1);
        }

        String receiptNo = receiptFrom(result.output());
        appendEvent(threadId, "RECEIPT", "回执号 " + receiptNo);
        transition(threadId, io.hospital.eqparts.domain.ThreadStatus.SUBMITTED,
                io.hospital.eqparts.domain.ThreadStatus.COMPLETED, "COMPLETED",
                "拿到回执号 " + receiptNo + "，工单进入库管审");
        return SubmitOutcome.completed(receiptNo, 1);
    }

    // ------------------------------------------------------------------
    // 追问（Task 25）：同一工单的第二轮问题引用第一轮已取数据，不发起新取数调用
    // ------------------------------------------------------------------

    /**
     * @param conclusions  缓存草稿里的结论（第一轮数据，直接引用）
     * @param newToolCalls 本轮新增的取数调用次数（追问恒为 0）
     * @param projection   多轮上下文投影（系统提示 + 工具摘要 + 最近 K 轮 + 未结结论）
     */
    public record FollowUpResult(
            List<Conclusion> conclusions,
            int newToolCalls,
            ContextProjector.Projection projection) {
    }

    public FollowUpResult followUp(String threadId, String question, int maxTurns, int maxChars) {
        AgentThreadRecord thread = repo.loadThread(threadId);
        if (thread == null || thread.draftJson() == null) {
            throw new IllegalStateException("线程 " + threadId + " 没有可引用的草稿；追问需要第一轮已取数");
        }
        long callsBefore = countToolCalls(repo.events(threadId));
        repo.appendEvent(threadId, "QUESTION_ASKED", question);

        // 追问不重复取数：直接从缓存草稿回答（工具调用零新增，可断言）。
        DispatchDraft draft = fromJson(thread.draftJson());
        ModeProfile profile = ModeProfile.of(thread.mode());
        ContextProjector.Projection projection = ContextProjector.project(
                threadId, repo, catalog, profile.persona(), maxTurns, maxChars);
        long callsAfter = countToolCalls(repo.events(threadId));

        // 投影条数与 token 估算落盘（线程账事件，复盘可查；不超配置上限由投影裁剪保证）。
        repo.appendEvent(threadId, "CONTEXT_PROJECTED",
                "投影 keptTurns=" + projection.keptTurns()
                        + " 条数=" + projection.messages().size()
                        + " token估算=" + projection.estimatedTokens()
                        + " 上限=" + maxChars + " 裁剪=" + projection.trimLog().size() + " 条");
        repo.appendEvent(threadId, "FOLLOWUP_ANSWERED",
                "引用第一轮数据回答（新增取数调用 " + (callsAfter - callsBefore) + " 次）");
        return new FollowUpResult(draft.conclusions(), (int) (callsAfter - callsBefore), projection);
    }

    private long countToolCalls(List<EventRecord> events) {
        return events.stream().filter(e -> "TOOL_CALL".equals(e.type())).count();
    }

    // ------------------------------------------------------------------
    // 取数与判定
    // ------------------------------------------------------------------

    @SuppressWarnings("unchecked")
    private List<Conclusion> fetchDataAndEvaluate(String threadId, TurnContext ctx, ModeProfile profile) {
        DemandRequest request = ctx.request();

        // 1) 读资产（绑定锚点）：失败 → 全部件标「未取到」，不编造。
        //    Task 26 分级：RECOVERABLE 重试 ≤ 矩阵上限；FATAL（如凭据无效）整轮停止。
        appendEvent(threadId, "TOOL_CALL", "read_asset assetNo=" + request.assetNo());
        ToolResult assetResult = dispatchWithRetry(threadId, AgentTools.READ_ASSET,
                Map.of("assetNo", request.assetNo()), profile);
        Map<String, Object> asset = null;
        if (assetResult.ok() && assetResult.output() instanceof Map<?, ?> m) {
            asset = (Map<String, Object>) m;
            appendEvent(threadId, "TOOL_RESULT", "read_asset 命中 " + request.assetNo());
        } else if (assetResult.failed()) {
            appendEvent(threadId, "TOOL_FAILED", "read_asset " + assetResult.failureDetail());
        } else {
            appendEvent(threadId, "TOOL_REJECTED", assetResult.rejectionReason());
        }

        if (asset == null) {
            List<Conclusion> all = new ArrayList<>();
            for (DemandRequest.DemandItem item : request.items()) {
                all.add(Conclusion.unresolved(item.sku(), item.qty(), ReasonCode.NOT_FETCHED,
                        "资产读取工具失败，本件标「未取到」，请稍后重试或换路径",
                        List.of(), List.of(),
                        List.of(SourceRef.jsonField("tool:read_asset", "assetNo", request.assetNo()))));
            }
            return all;
        }

        // 2) 逐件读库存与占用：单件失败只拖累单件。
        List<PartsSnapshot> snapshots = new ArrayList<>();
        Map<String, String> failedItems = new LinkedHashMap<>();
        for (DemandRequest.DemandItem item : request.items()) {
            appendEvent(threadId, "TOOL_CALL",
                    "read_parts sku=" + item.sku() + " warehouse=" + ctx.warehouse());
            ToolResult partsResult = dispatchWithRetry(threadId, AgentTools.READ_PARTS,
                    Map.of("sku", item.sku(), "warehouse", ctx.warehouse() == null ? "" : ctx.warehouse()),
                    profile);
            if (partsResult.ok() && partsResult.output() instanceof Map<?, ?> m) {
                snapshots.add(merge(threadId, request, asset, (Map<String, Object>) m, item.sku()));
                appendEvent(threadId, "TOOL_RESULT", "read_parts 命中 " + item.sku());
            } else if (partsResult.failed()) {
                failedItems.put(item.sku(), partsResult.failureDetail());
                appendEvent(threadId, "TOOL_FAILED",
                        "read_parts sku=" + item.sku() + " " + partsResult.failureDetail());
            } else {
                String why = partsResult.rejectionReason() != null
                        ? partsResult.rejectionReason() : "工具返回结构不符合契约";
                failedItems.put(item.sku(), why);
                appendEvent(threadId, "TOOL_REJECTED", why);
            }
        }

        // 3) 读保修条款（可选补全）：失败不阻断，保修字段以资产档案为准。
        appendEvent(threadId, "TOOL_CALL", "read_warranty assetNo=" + request.assetNo());
        ToolResult warrantyResult = dispatchWithRetry(threadId, AgentTools.READ_WARRANTY,
                Map.of("assetNo", request.assetNo()), profile);
        if (warrantyResult.failed()) {
            appendEvent(threadId, "TOOL_FAILED", "read_warranty " + warrantyResult.failureDetail());
        } else if (warrantyResult.ok()) {
            appendEvent(threadId, "TOOL_RESULT", "read_warranty 完成");
        }

        // 4) 判定内核出结论；取数失败的件替换为「未取到」。
        List<Conclusion> conclusions =
                new BindingEngine("agent-thread:" + threadId).evaluate(request, snapshots);
        if (!failedItems.isEmpty()) {
            List<Conclusion> patched = new ArrayList<>();
            for (Conclusion c : conclusions) {
                String failure = failedItems.get(c.sku());
                if (failure != null) {
                    patched.add(Conclusion.unresolved(c.sku(), c.demandQty(), ReasonCode.NOT_FETCHED,
                            "取数工具失败，本件标「未取到」：" + failure,
                            List.of(), List.of(),
                            List.of(SourceRef.jsonField("tool:read_parts", "sku", c.sku()))));
                } else {
                    patched.add(c);
                }
            }
            // 需求里有、结论里没有的失败件（引擎未产出）也补上。
            for (Map.Entry<String, String> e : failedItems.entrySet()) {
                boolean covered = patched.stream().anyMatch(c -> c.sku().equals(e.getKey()));
                if (!covered) {
                    int qty = request.items().stream()
                            .filter(i -> i.sku().equals(e.getKey())).findFirst()
                            .map(DemandRequest.DemandItem::qty).orElse(1);
                    patched.add(Conclusion.unresolved(e.getKey(), qty, ReasonCode.NOT_FETCHED,
                            "取数工具失败，本件标「未取到」：" + e.getValue(),
                            List.of(), List.of(),
                            List.of(SourceRef.jsonField("tool:read_parts", "sku", e.getKey()))));
                }
            }
            conclusions = patched;
        }
        return conclusions;
    }

    private PartsSnapshot merge(String threadId, DemandRequest request,
                                Map<String, Object> asset, Map<String, Object> parts, String sku) {
        SourceRef ref = new SourceRef("tool:read_parts", "warehouse=" + request.assetNo(),
                0, "备件料号", str(parts.get("sku")));
        return new PartsSnapshot(
                request.woNo(),
                str(asset.get("assetNo")),
                str(asset.get("model")),
                str(asset.get("suffix")),
                str(asset.get("serialNo")),
                str(parts.get("sku")),
                integer(parts.get("onHand")),
                integer(parts.get("reserved")),
                str(parts.get("inTransitEta")),
                str(parts.get("location")),
                str(asset.get("warrantyFrom")),
                str(asset.get("warrantyTo")),
                str(asset.get("vendor")),
                str(asset.get("contractNo")),
                ref);
    }

    // ------------------------------------------------------------------
    // 草稿组装与状态迁移
    // ------------------------------------------------------------------

    private DispatchDraft buildDraft(AgentThreadRecord thread, TurnContext ctx,
                                     List<Conclusion> conclusions, String modeZh,
                                     DispatchDraft.SubmitGate gate) {
        int accept = (int) conclusions.stream().filter(c -> c.verdict() == Verdict.ACCEPT).count();
        int reject = (int) conclusions.stream().filter(c -> c.verdict() == Verdict.REJECT).count();
        int unresolved = (int) conclusions.stream().filter(c -> c.verdict() == Verdict.UNRESOLVED).count();
        return new DispatchDraft(
                "DRAFT-" + ctx.request().woNo() + "-" + thread.threadId(),
                java.time.LocalDateTime.now().format(
                        java.time.format.DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss")),
                modeZh,
                ctx.request().woNo(),
                ctx.request().assetNo(),
                ctx.request().model(),
                ctx.request().suffix(),
                ctx.request().faultDate(),
                "agent-tools",
                null,
                snapshotsSize(conclusions),
                conclusions,
                new DispatchDraft.Summary(conclusions.size(), accept, reject, unresolved),
                gate);
    }

    private int snapshotsSize(List<Conclusion> conclusions) {
        return conclusions.size();
    }

    private void transition(String threadId, io.hospital.eqparts.domain.ThreadStatus from,
                            io.hospital.eqparts.domain.ThreadStatus to,
                            String eventType, String payload) {
        transition(threadId, from, to, eventType, payload, null);
    }

    /**
     * CAS 状态迁移 + 事件留痕。
     *
     * @param draftJsonToSave 非 null 时随迁移落新草稿；null 表示保持线程账里的现有草稿
     */
    private void transition(String threadId, io.hospital.eqparts.domain.ThreadStatus from,
                            io.hospital.eqparts.domain.ThreadStatus to,
                            String eventType, String payload, String draftJsonToSave) {
        AgentThreadRecord current = repo.loadThread(threadId);
        if (current == null) {
            throw new IllegalStateException("线程不存在：" + threadId);
        }
        if (current.status() != from || !from.canTransitionTo(to)) {
            // 先留痕再抛错：谁想把线程从哪跳到哪，复盘可查。
            appendEvent(threadId, "ILLEGAL_TRANSITION",
                    "请求 " + from.zh() + " → " + to.zh() + "，实际处于 " + current.status().zh());
            throw new IllegalThreadTransitionException(threadId, current.status(), to);
        }
        String effectiveDraft = draftJsonToSave != null ? draftJsonToSave : current.draftJson();
        boolean ok = repo.updateIfStatus(threadId, from, to, effectiveDraft);
        if (!ok) {
            appendEvent(threadId, "ILLEGAL_TRANSITION",
                    "CAS 落败：" + from.zh() + " → " + to.zh() + " 被并发迁移抢先");
            throw new IllegalThreadTransitionException(threadId, current.status(), to);
        }
        appendEvent(threadId, eventType, payload);
    }

    private void appendEvent(String threadId, String type, String payload) {
        repo.appendEvent(threadId, type, payload);
    }

    private String receiptFrom(Object output) {
        if (output instanceof Map<?, ?> m) {
            Object receipt = m.get("receiptNo");
            if (receipt != null) {
                return String.valueOf(receipt);
            }
        }
        return String.valueOf(output);
    }

    private String toJson(DispatchDraft draft) {
        try {
            return MAPPER.writeValueAsString(draft);
        } catch (Exception e) {
            throw new IllegalStateException("草稿序列化失败", e);
        }
    }

    private DispatchDraft fromJson(String json) {
        try {
            return MAPPER.readValue(json, DispatchDraft.class);
        } catch (Exception e) {
            throw new IllegalStateException("草稿反序列化失败", e);
        }
    }

    private static String str(Object v) {
        return v == null ? null : String.valueOf(v);
    }

    private static Integer integer(Object v) {
        if (v == null) {
            return null;
        }
        if (v instanceof Number n) {
            return n.intValue();
        }
        try {
            return Integer.valueOf(String.valueOf(v).trim());
        } catch (NumberFormatException e) {
            return null;
        }
    }
}