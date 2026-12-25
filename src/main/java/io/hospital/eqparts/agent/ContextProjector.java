package io.hospital.eqparts.agent;

import io.hospital.eqparts.audit.ThreadRepository;
import io.hospital.eqparts.domain.Conclusion;
import io.hospital.eqparts.domain.DispatchDraft;
import io.hospital.eqparts.domain.Verdict;
import io.hospital.eqparts.gateway.ModelGateway;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.util.ArrayList;
import java.util.List;

/**
 * 多轮上下文投影（Task 25，agent v2）。
 *
 * <p>第 N 轮的模型输入 = **系统提示 + 工具摘要 + 最近 K 轮问答 + 未结结论**。
 * 窗口溢出时按优先级裁剪：系统提示与工具摘要永不裁、未结结论（拒判/待人工）
 * 永不裁，问答从最旧一轮开始裁；**裁掉了什么记入裁剪日志**（进审计包，Task 29）。
 *
 * <p>token 估算：中文字符 ≈ 1 token 的确定性启发（无外部分词器依赖）；
 * 估算值随投影落审计，溢出判定以估算为准。
 *
 * <p>泄漏纪律：投影只取事件账与草稿里的业务字段；凭据不进事件账
 * （AgentLoop/写回客户端的凭据边界），因此上下文全文扫描无凭据。
 */
public final class ContextProjector {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    public record Projection(
            List<ModelGateway.ChatMessage> messages,
            List<String> trimLog,
            int estimatedTokens,
            int keptTurns) {
    }

    private ContextProjector() {
    }

    /**
     * @param maxTurns  最多保留的问答轮数（K）
     * @param maxChars  上下文字符预算（token 估算口径）；超出按优先级裁剪
     */
    public static Projection project(String threadId, ThreadRepository repo, ToolCatalog catalog,
                                     String persona, int maxTurns, int maxChars) {
        AgentThreadRecord thread = repo.loadThread(threadId);
        List<EventRecord> all = repo.events(threadId);

        // 1) 工具摘要（永不裁）。
        StringBuilder toolSummary = new StringBuilder("可用工具：");
        for (ToolContract t : catalog.all()) {
            toolSummary.append(t.name()).append("（").append(t.family().zh()).append("）；");
        }

        // 2) 未结结论（拒判/待人工）—— 永不裁。
        List<Conclusion> open = openConclusions(thread);
        StringBuilder openText = new StringBuilder();
        for (Conclusion c : open) {
            openText.append("- ").append(c.sku()).append("：")
                    .append(c.verdict().zh()).append("（").append(c.reason().zh()).append("）")
                    .append(c.detail() == null ? "" : " · " + c.detail()).append("\n");
        }

        // 3) 问答轮次（按 TURN_STARTED 分组）。
        List<List<EventRecord>> turns = groupByTurn(all);

        // 4) 裁剪：轮数超 K 或字符超预算 → 从最旧一轮开始裁，记裁剪日志。
        List<String> trimLog = new ArrayList<>();
        int keptFrom = Math.max(0, turns.size() - maxTurns);
        for (int i = 0; i < keptFrom; i++) {
            trimLog.add("裁掉第 " + (i + 1) + " 轮问答（超出最近 " + maxTurns + " 轮窗口）："
                    + turnSummary(turns.get(i)));
        }
        List<List<EventRecord>> kept = new ArrayList<>(turns.subList(keptFrom, turns.size()));

        // 字符预算裁剪（未结结论与工具摘要不参与裁剪）。
        while (kept.size() > 1 && estimateTurnChars(kept, openText, toolSummary) > maxChars) {
            List<EventRecord> oldest = kept.remove(0);
            trimLog.add("裁掉第 " + (turns.size() - kept.size()) + " 轮问答（超出字符预算 "
                    + maxChars + "）：" + turnSummary(oldest));
        }

        // 5) 组装消息。
        List<ModelGateway.ChatMessage> messages = new ArrayList<>();
        messages.add(ModelGateway.ChatMessage.system(
                persona + "\n" + toolSummary
                        + (open.isEmpty() ? "" : "\n未结结论（优先回应）：\n" + openText)));
        for (List<EventRecord> turn : kept) {
            for (EventRecord e : turn) {
                if ("QUESTION_ASKED".equals(e.type()) || "TURN_STARTED".equals(e.type())) {
                    messages.add(ModelGateway.ChatMessage.user(e.payload()));
                } else if (isAnswerBearing(e)) {
                    messages.add(ModelGateway.ChatMessage.assistant(
                            e.type() + "：" + e.payload()));
                }
            }
        }
        return new Projection(List.copyOf(messages), List.copyOf(trimLog),
                estimateChars(messages, openText, toolSummary), kept.size());
    }

    private static boolean isAnswerBearing(EventRecord e) {
        return switch (e.type()) {
            case "TOOL_RESULT", "DRAFT_SAVED", "SUSPENDED", "CONFIRMED", "RECEIPT",
             "COMPLETED", "QUERY_ONLY", "GATE_BLOCKED", "SUBMIT_BLOCKED_BY_MODE" -> true;
            default -> false;
        };
    }

    private static String turnSummary(List<EventRecord> turn) {
        if (turn.isEmpty()) {
            return "（空轮）";
        }
        return turn.get(0).type() + " @" + turn.get(0).at() + " 共 " + turn.size() + " 条事件";
    }

    private static List<List<EventRecord>> groupByTurn(List<EventRecord> all) {
        List<List<EventRecord>> turns = new ArrayList<>();
        List<EventRecord> current = new ArrayList<>();
        for (EventRecord e : all) {
            if ("TURN_STARTED".equals(e.type()) && !current.isEmpty()) {
                turns.add(current);
                current = new ArrayList<>();
            }
            current.add(e);
        }
        if (!current.isEmpty()) {
            turns.add(current);
        }
        return turns;
    }

    private static List<Conclusion> openConclusions(AgentThreadRecord thread) {
        if (thread == null || thread.draftJson() == null) {
            return List.of();
        }
        try {
            DispatchDraft draft = MAPPER.readValue(thread.draftJson(), DispatchDraft.class);
            List<Conclusion> open = new ArrayList<>();
            for (Conclusion c : draft.conclusions()) {
                if (c.verdict() != Verdict.ACCEPT) {
                    open.add(c);
                }
            }
            return open;
        } catch (Exception e) {
            return List.of();
        }
    }

    /** 字符估算（中文字符 ≈ 1 token 的确定性启发）。 */
    public static int estimateChars(List<ModelGateway.ChatMessage> messages,
                                    StringBuilder openText, StringBuilder toolSummary) {
        int chars = openText.length() + toolSummary.length();
        for (ModelGateway.ChatMessage m : messages) {
            chars += m.content() == null ? 0 : m.content().length();
        }
        return chars;
    }

    private static int estimateTurnChars(List<List<EventRecord>> turns,
                                         StringBuilder openText, StringBuilder toolSummary) {
        int chars = openText.length() + toolSummary.length();
        for (List<EventRecord> turn : turns) {
            for (EventRecord e : turn) {
                chars += e.payload() == null ? 0 : e.payload().length();
            }
        }
        return chars;
    }
}