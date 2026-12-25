package io.hospital.eqparts.binding;

import io.hospital.eqparts.domain.Conclusion;
import io.hospital.eqparts.domain.ConfirmState;
import io.hospital.eqparts.domain.Verdict;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * R6 写回闸门判定（spec.md §6 R6 / §5「确认 / 回写」维度）。
 *
 * <p>闸门未过 → 写回客户端根本不被调用（出站调用计数恒为 0），
 * 不依赖对端拒绝。放行条件（缺一不可）：
 * <ol>
 *   <li>全部结论为 {@link Verdict#ACCEPT}；</li>
 *   <li>全部条目 {@link ConfirmState#CONFIRMED}（逐条勾选，谁勾的、何时勾的留痕）；</li>
 *   <li>保外条目另需成本二次确认（{@code costConfirmed == true}）——
 *       保修口径属经验推断（spec.md §13），保外花钱必须人点头。</li>
 * </ol>
 *
 * <p>每一次判定都给出「还差什么」的工程师能看懂的中文，并列出阻塞条目。
 */
public final class SubmitGateEvaluator {

    /** 一条 Confirmation = 工程师对某个件号的勾选动作（留痕：谁 / 何时 / 勾了哪条）。 */
    public record ItemConfirmation(
            String sku,
            ConfirmState state,
            boolean costConfirmed,
            String confirmedBy,
            String confirmedAt) {
    }

    /**
     * @param open          是否允许外发递交
     * @param reason        为什么还不行（或已放行的说明）
     * @param externalCalls 闸门评估本身不产生外发调用，恒为 0
     * @param blockingItems 阻塞条目明细（件号 + 原因），空表示无阻塞
     */
    public record GateDecision(
            boolean open,
            String reason,
            int externalCalls,
            List<Map<String, String>> blockingItems) {

        /** 转成草稿里的闸门快照（窗口只认 SubmitGate，阻塞明细留在评估器侧）。 */
        public io.hospital.eqparts.domain.DispatchDraft.SubmitGate toGate() {
            return new io.hospital.eqparts.domain.DispatchDraft.SubmitGate(
                    open, reason, externalCalls);
        }
    }

    private SubmitGateEvaluator() {
    }

    public static GateDecision evaluate(List<Conclusion> conclusions,
                                        List<ItemConfirmation> confirmations) {
        Map<String, ItemConfirmation> bySku = new LinkedHashMap<>();
        for (ItemConfirmation c : confirmations) {
            bySku.put(c.sku(), c);
        }

        List<Map<String, String>> blocking = new ArrayList<>();
        int notAccepted = 0;
        int notConfirmed = 0;
        int missingCostConfirm = 0;

        for (Conclusion c : conclusions) {
            if (c.verdict() != Verdict.ACCEPT) {
                notAccepted++;
                blocking.add(block(c.sku(), "判定未通过：" + c.verdict().zh() + "（" + c.reason().zh() + "）"));
                continue;
            }
            ItemConfirmation conf = bySku.get(c.sku());
            if (conf == null || conf.state() != ConfirmState.CONFIRMED) {
                notConfirmed++;
                blocking.add(block(c.sku(), conf == null
                        ? "尚无人工确认记录，请工程师逐条勾选"
                        : "确认状态为「" + conf.state().zh() + "」，未达 CONFIRMED"));
                continue;
            }
            if ("保外".equals(c.warrantyState()) && !conf.costConfirmed()) {
                missingCostConfirm++;
                blocking.add(block(c.sku(), "保外条目需成本二次确认（CONFIRMED_COST）"));
            }
        }

        if (!blocking.isEmpty()) {
            StringBuilder reason = new StringBuilder();
            if (notAccepted > 0) {
                reason.append("尚有 ").append(notAccepted).append(" 条未通过判定；");
            }
            if (notConfirmed > 0) {
                reason.append(notConfirmed).append(" 条未逐条确认；");
            }
            if (missingCostConfirm > 0) {
                reason.append(missingCostConfirm).append(" 条保外未做成本二次确认；");
            }
            reason.append("闸门未过，不产生任何外发调用");
            return new GateDecision(false, reason.toString(), 0, List.copyOf(blocking));
        }
        return new GateDecision(true,
                "全部条目已确认" + (hasOutOfWarranty(conclusions) ? "（含保外成本二次确认）" : "")
                        + "，允许递交；递交动作的外发计数由写回客户端记录",
                0, List.of());
    }

    private static boolean hasOutOfWarranty(List<Conclusion> conclusions) {
        return conclusions.stream().anyMatch(c -> "保外".equals(c.warrantyState()));
    }

    private static Map<String, String> block(String sku, String why) {
        Map<String, String> m = new LinkedHashMap<>();
        m.put("sku", sku);
        m.put("why", why);
        return m;
    }
}