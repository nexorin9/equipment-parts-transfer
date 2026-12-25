package io.hospital.eqparts.audit;

import io.hospital.eqparts.agent.AgentThreadRecord;
import io.hospital.eqparts.agent.EventRecord;
import io.hospital.eqparts.domain.ThreadStatus;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 线程账回放视图 + 可带走的审计包导出（Task 29，audit v2）。
 *
 * <p>「当时依据是什么」是复盘与内审的真实问题。本类把线程账变成：
 * <ul>
 *   <li><b>回放视图</b>：按线程顺序渲染「提问 → 取数 → 结论 → 确认 → 递交 → 回执」
 *       全链路，每步带时间戳与出处定位（点回工具调用/草稿版本/确认记录/对端回执）；</li>
 *   <li><b>断点续放</b>：从任意事件点重放到末尾，重建状态与原线程一致；</li>
 *   <li><b>审计包导出</b>：单线程 Markdown 与 JSON 两种格式（脱敏：不含凭据，
 *       本产品本无患者数据），含幂等键与回执号便于与对端对账。</li>
 * </ul>
 *
 * <p>纯函数导出：同输入同输出（无时间戳注入），重跑对拍一致。
 */
public final class AuditPackageExporter {

    /** 幂等键条目（审计包对账用）。 */
    public record IdemEntry(
            String key,
            String woNo,
            String sku,
            String batchKey,
            String receiptNo,
            String state) {

        public static IdemEntry from(IdempotencyStore.Entry e) {
            return new IdemEntry(e.key(), e.woNo(), e.sku(), e.batchKey(), e.receiptNo(), e.state());
        }
    }

    /** 回放一步：seq + 时间戳 + 阶段 + 事件类型 + 内容 + 出处定位。 */
    public record ReplayStep(
            long seq,
            String at,
            String stage,
            String type,
            String payload,
            String sourceLocator) {
    }

    /** 断点续放结果：尾部步骤 + 重建状态。 */
    public record ReplayState(List<ReplayStep> steps, ThreadStatus derivedStatus) {
    }

    private AuditPackageExporter() {
    }

    /** 阶段分类：提问 / 取数 / 结论 / 确认 / 递交 / 回执 / 撤回 / 追问 / 留痕。 */
    public static String stageOf(String type) {
        return switch (type) {
            case "QUESTION_ASKED", "TURN_STARTED" -> "提问";
            case "TOOL_CALL", "TOOL_RESULT", "TOOL_FAILED", "TOOL_REJECTED", "TOOL_RETRY",
             "TOOL_EXHAUSTED", "TOOL_CONTRACT_VIOLATION", "ROUND_FATAL" -> "取数";
            case "DRAFT_SAVED", "DRAFT_VERSION_SAVED", "REDRAFTED", "DRAFT_REJECTED",
             "QUERY_ONLY" -> "结论";
            case "ITEM_CONFIRMED", "CONFIRMED", "CONFIRMED_TRANSITION" -> "确认";
            case "SUBMITTED", "SUBMIT_REJECTED", "SUBMIT_FAILED", "GATE_BLOCKED",
             "SUBMIT_BLOCKED_BY_MODE" -> "递交";
            case "RECEIPT", "COMPLETED" -> "回执";
            case "WITHDRAWN", "WITHDRAW_REJECTED", "DRAFT_VERSION_INVALIDATED",
             "WITHDRAW_TRANSITION", "REDRAFT_REJECTED" -> "撤回";
            case "CONTEXT_PROJECTED", "FOLLOWUP_ANSWERED" -> "追问";
            default -> "留痕";
        };
    }

    /** 出处定位：每步点回具体数据来源。 */
    public static String locatorOf(EventRecord e) {
        String p = e.payload() == null ? "" : e.payload();
        return switch (e.type()) {
            case "TOOL_CALL", "TOOL_RESULT", "TOOL_FAILED", "TOOL_RETRY", "TOOL_EXHAUSTED",
             "TOOL_CONTRACT_VIOLATION", "ROUND_FATAL" -> "工具调用账：" + p;
            case "RECEIPT" -> "对端回执：" + p;
            case "DRAFT_VERSION_SAVED", "DRAFT_VERSION_INVALIDATED", "DRAFT_SAVED", "REDRAFTED" ->
                "草稿版本账：" + p;
            case "ITEM_CONFIRMED", "CONFIRMED", "CONFIRMED_TRANSITION" -> "确认记录：" + p;
            case "SUBMITTED", "SUBMIT_FAILED", "SUBMIT_REJECTED" -> "递交记录：" + p;
            default -> "事件账 seq " + e.seq() + "（" + p + "）";
        };
    }

    /** 完整回放视图：提问 → 取数 → 结论 → 确认 → 递交 → 回执，每步带时间戳与出处。 */
    public static List<ReplayStep> render(String threadId, ThreadRepository repo) {
        List<ReplayStep> steps = new ArrayList<>();
        for (EventRecord e : repo.events(threadId)) {
            steps.add(new ReplayStep(e.seq(), e.at(), stageOf(e.type()), e.type(),
                    e.payload(), locatorOf(e)));
        }
        return steps;
    }

    /**
     * 断点续放：从 afterSeq 之后重放到末尾，重建状态。
     * 重建口径：尾部事件里的状态迁移事件依次应用，最终状态 = 最后一个迁移。
     * 断点须落在最后一个状态迁移之前，重建状态才与原线程一致（测试断言）。
     */
    public static ReplayState replayFrom(String threadId, ThreadRepository repo, long afterSeq) {
        List<ReplayStep> steps = new ArrayList<>();
        ThreadStatus status = ThreadStatus.IDLE;
        for (EventRecord e : repo.eventsFrom(threadId, afterSeq)) {
            steps.add(new ReplayStep(e.seq(), e.at(), stageOf(e.type()), e.type(),
                    e.payload(), locatorOf(e)));
            status = deriveStatus(e.type(), status);
        }
        return new ReplayState(List.copyOf(steps), status);
    }

    private static ThreadStatus deriveStatus(String type, ThreadStatus current) {
        return switch (type) {
            case "TURN_STARTED" -> ThreadStatus.RUNNING;
            case "DRAFT_SAVED" -> ThreadStatus.DRAFTED;
            case "SUSPENDED", "REDRAFTED" -> ThreadStatus.AWAITING_CONFIRMATION;
            case "WITHDRAWN", "WITHDRAW_TRANSITION" -> ThreadStatus.DRAFTED;
            case "CONFIRMED_TRANSITION" -> ThreadStatus.CONFIRMED;
            case "SUBMITTED" -> ThreadStatus.SUBMITTED;
            case "SUBMIT_FAILED" -> ThreadStatus.REJECTED;
            case "COMPLETED" -> ThreadStatus.COMPLETED;
            default -> current;
        };
    }

    /** 审计包 Markdown（人读，可带走）。 */
    public static String toMarkdown(String threadId, AgentThreadRecord thread,
                                    List<ReplayStep> steps, List<IdemEntry> idemEntries) {
        StringBuilder sb = new StringBuilder();
        sb.append("# 线程账审计包 · ").append(threadId).append("\n\n");
        sb.append("- 工单：").append(thread == null ? "—" : thread.woNo()).append("\n");
        sb.append("- 资产：").append(thread == null ? "—" : thread.assetNo()).append("\n");
        sb.append("- 模式：").append(thread == null ? "—" : thread.mode().zh()).append("\n");
        sb.append("- 当前状态：").append(thread == null ? "—" : thread.status().zh()).append("\n");
        sb.append("- 脱敏声明：本包不含凭据与患者数据（本产品本无患者数据）。\n\n");
        sb.append("## 全链路回放（提问 → 取数 → 结论 → 确认 → 递交 → 回执）\n\n");
        sb.append("| seq | 时间 | 阶段 | 事件 | 内容 | 出处定位 |\n");
        sb.append("|---|---|---|---|---|---|\n");
        for (ReplayStep s : steps) {
            sb.append("| ").append(s.seq())
                    .append(" | ").append(s.at())
                    .append(" | ").append(s.stage())
                    .append(" | ").append(s.type())
                    .append(" | ").append(escapeCell(s.payload()))
                    .append(" | ").append(escapeCell(s.sourceLocator()))
                    .append(" |\n");
        }
        sb.append("\n## 幂等键与回执（与对端对账用）\n\n");
        if (idemEntries == null || idemEntries.isEmpty()) {
            sb.append("（本线程暂无外发递交，无幂等键记录。）\n");
        } else {
            sb.append("| 幂等键 | 工单 | 件号 | 批次键 | 回执号 | 状态 |\n");
            sb.append("|---|---|---|---|---|---|\n");
            for (IdemEntry e : idemEntries) {
                sb.append("| ").append(e.key()).append(" | ").append(e.woNo())
                        .append(" | ").append(e.sku()).append(" | ").append(e.batchKey())
                        .append(" | ").append(e.receiptNo() == null ? "—" : e.receiptNo())
                        .append(" | ").append(e.state()).append(" |\n");
            }
        }
        return sb.toString();
    }

    /** 审计包 JSON（机器可读，可带走）。 */
    public static String toJson(String threadId, AgentThreadRecord thread,
                                List<ReplayStep> steps, List<IdemEntry> idemEntries) {
        StringBuilder sb = new StringBuilder();
        sb.append("{\n");
        sb.append("  \"spec\": \"audit-package/v1\",\n");
        sb.append("  \"threadId\": ").append(q(threadId)).append(",\n");
        sb.append("  \"woNo\": ").append(q(thread == null ? null : thread.woNo())).append(",\n");
        sb.append("  \"assetNo\": ").append(q(thread == null ? null : thread.assetNo())).append(",\n");
        sb.append("  \"mode\": ").append(q(thread == null ? null : thread.mode().name())).append(",\n");
        sb.append("  \"status\": ").append(q(thread == null ? null : thread.status().name())).append(",\n");
        sb.append("  \"redaction\": ").append(q("不含凭据与患者数据")).append(",\n");
        sb.append("  \"steps\": [\n");
        for (int i = 0; i < steps.size(); i++) {
            ReplayStep s = steps.get(i);
            sb.append("    {\"seq\": ").append(s.seq())
                    .append(", \"at\": ").append(q(s.at()))
                    .append(", \"stage\": ").append(q(s.stage()))
                    .append(", \"type\": ").append(q(s.type()))
                    .append(", \"payload\": ").append(q(s.payload()))
                    .append(", \"sourceLocator\": ").append(q(s.sourceLocator()))
                    .append("}").append(i < steps.size() - 1 ? "," : "").append("\n");
        }
        sb.append("  ],\n");
        sb.append("  \"idempotency\": [\n");
        List<IdemEntry> entries = idemEntries == null ? List.of() : idemEntries;
        for (int i = 0; i < entries.size(); i++) {
            IdemEntry e = entries.get(i);
            sb.append("    {\"key\": ").append(q(e.key()))
                    .append(", \"woNo\": ").append(q(e.woNo()))
                    .append(", \"sku\": ").append(q(e.sku()))
                    .append(", \"batchKey\": ").append(q(e.batchKey()))
                    .append(", \"receiptNo\": ").append(q(e.receiptNo()))
                    .append(", \"state\": ").append(q(e.state()))
                    .append("}").append(i < entries.size() - 1 ? "," : "").append("\n");
        }
        sb.append("  ]\n");
        sb.append("}\n");
        return sb.toString();
    }

    /**
     * 导出审计包：Markdown + JSON 双格式落 outDir。
     *
     * @return 两个落盘路径
     */
    public static List<Path> exportPackage(String threadId, Path outDir,
                                           ThreadRepository repo, AgentThreadRecord thread,
                                           List<IdemEntry> idemEntries) throws IOException {
        Files.createDirectories(outDir);
        List<ReplayStep> steps = render(threadId, repo);
        Path md = outDir.resolve("audit-" + threadId + ".md");
        Path json = outDir.resolve("audit-" + threadId + ".json");
        Files.writeString(md, toMarkdown(threadId, thread, steps, idemEntries), StandardCharsets.UTF_8);
        Files.writeString(json, toJson(threadId, thread, steps, idemEntries), StandardCharsets.UTF_8);
        // 脱敏自检：导出内容凭据形态扫描必须零命中，否则拒绝交付。
        String both = Files.readString(md, StandardCharsets.UTF_8)
                + Files.readString(json, StandardCharsets.UTF_8);
        List<String> hits = scanForCredentials(both);
        if (!hits.isEmpty()) {
            Files.deleteIfExists(md);
            Files.deleteIfExists(json);
            throw new IllegalStateException("审计包脱敏扫描未过，拒绝交付：" + hits);
        }
        return List.of(md, json);
    }

    /** 脱敏扫描：凭据形态（Bearer / api_key= / token= / password= / sk- 前缀）命中清单。 */
    public static List<String> scanForCredentials(String text) {
        List<String> hits = new ArrayList<>();
        String lower = text.toLowerCase();
        if (text.contains("Bearer ")) {
            hits.add("Bearer 头");
        }
        if (lower.contains("api_key=") || lower.contains("apikey=")) {
            hits.add("api_key 赋值");
        }
        if (lower.contains("token=")) {
            hits.add("token 赋值");
        }
        if (lower.contains("password=")) {
            hits.add("password 赋值");
        }
        if (text.contains("sk-")) {
            hits.add("sk- 前缀");
        }
        return hits;
    }

    private static String q(String s) {
        return s == null ? "null" : "\"" + s.replace("\\", "\\\\").replace("\"", "\\\"")
                .replace("\n", "\\n").replace("\r", "\\r").replace("\t", "\\t") + "\"";
    }

    private static String escapeCell(String s) {
        return s == null ? "" : s.replace("|", "\\|").replace("\n", " ");
    }

    /** 供测试与工作台复用的键值视图。 */
    public static Map<String, Object> stepToMap(ReplayStep s) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("seq", s.seq());
        m.put("at", s.at());
        m.put("stage", s.stage());
        m.put("type", s.type());
        m.put("payload", s.payload());
        m.put("sourceLocator", s.sourceLocator());
        return m;
    }
}