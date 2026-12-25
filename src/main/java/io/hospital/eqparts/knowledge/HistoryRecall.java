package io.hospital.eqparts.knowledge;

import io.hospital.eqparts.domain.SourceRef;

import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 历史结案工单同构件召回（Task 31，knowledge v3）。
 *
 * <p>工程师最想知道的是「这台机器以前是不是换过这个件」。本类以
 * **机型 + 后缀 + 故障现象关键词**检索历史结案工单（SourceSegmenter 的
 * HISTORY_ORDER 字段块分段），取实际更换件号与取料库位。
 *
 * <p>边界纪律（硬约束）：
 * <ul>
 *   <li>历史结论**只进候选提示列表，不改变任何判定结论**——BindingEngine
 *       不消费本类；回归测试断言判定结论不随召回结果变化；</li>
 *   <li>每条召回带工单号 + 结案日期 + 更换件号 + 库位 + 出处定位（可点回原记录）；</li>
 *   <li>时间衰减：超过有效年限（{@link #VALID_YEARS}）的记录标
 *       「历史参考 · 需核实」，不丢弃但不当强证据；</li>
 *   <li>无同构历史时明确返回「无同构历史记录」，**不编造相似案例**；</li>
 *   <li>同机型不同后缀**不算同构**（只作诚实提示计数）。</li>
 * </ul>
 */
public final class HistoryRecall {

    /** 历史证据有效年限（与 AlternativeMatrix.EVIDENCE_VALID_YEARS 同口径）。 */
    public static final int VALID_YEARS = 5;

    /** 一条召回结果。 */
    public record RecallHit(
            String woNo,
            String closedAt,
            String model,
            String suffix,
            String phenomenon,
            String swappedSku,
            String pickLocation,
            boolean stale,
            SourceRef sourceRef) {

        /** 人读的一行：单号 + 结案日 + 更换件号 + 库位 + 时效标记。 */
        public String display() {
            return woNo + "（结案 " + (closedAt == null ? "?" : closedAt) + "）换过 "
                    + swappedSku + "，取料 " + (pickLocation == null ? "?" : pickLocation)
                    + (stale ? " · 历史参考 · 需核实" : "");
        }
    }

    /** 召回结果：命中列表 + 横幅 + 同机型不同后缀提示计数。 */
    public record RecallResult(
            List<RecallHit> hits,
            String banner,
            int sameModelDifferentSuffixCount) {

        public boolean hasHistory() {
            return !hits.isEmpty();
        }
    }

    private HistoryRecall() {
    }

    /**
     * 相似召回。
     *
     * @param index             检索域索引（含 HISTORY_ORDER 分段）
     * @param model             当前机型（全等才算同构）
     * @param suffix            当前后缀（一致才算同构；空 = 不限）
     * @param phenomenonKeyword 故障现象关键词（包含即命中；空 = 不限）
     * @param referenceDate     参照日期（时间衰减基准；null = 今天）
     */
    public static RecallResult recall(KnowledgeIndex index, String model, String suffix,
                                      String phenomenonKeyword, LocalDate referenceDate) {
        LocalDate ref = referenceDate == null ? LocalDate.now() : referenceDate;
        List<DocumentSegment> segs = index.byType(SourceType.HISTORY_ORDER);

        // 1) 字段块按工单号顺序归组（字段块文档按工单顺序排列，「工单号」行起新组）。
        Map<String, Map<String, String>> orders = new LinkedHashMap<>();
        Map<String, Integer> orderRow = new LinkedHashMap<>();
        Map<String, String> current = null;
        for (DocumentSegment s : segs) {
            String[] kv = splitField(s.text());
            if (kv == null) {
                continue;
            }
            if ("工单号".equals(kv[0])) {
                current = new LinkedHashMap<>();
                orders.put(kv[1], current);
                orderRow.put(kv[1], s.lineStart());
            } else if (current != null) {
                current.put(kv[0], kv[1]);
            }
        }

        // 2) 同构过滤：机型全等 + 后缀一致 + 现象含关键词。
        List<RecallHit> hits = new ArrayList<>();
        int sameModelDiffSuffix = 0;
        for (Map.Entry<String, Map<String, String>> e : orders.entrySet()) {
            String woNo = e.getKey();
            Map<String, String> f = e.getValue();
            String orderModel = f.get("机型");
            String orderSuffix = f.get("后缀");
            if (orderModel == null || !orderModel.equals(model)) {
                continue;
            }
            boolean suffixOk = suffix == null || suffix.isBlank()
                    || (orderSuffix != null && orderSuffix.equals(suffix));
            if (!suffixOk) {
                sameModelDiffSuffix++;
                continue; // 同机型不同后缀：不算同构。
            }
            String phenomenon = f.get("故障现象");
            if (phenomenonKeyword != null && !phenomenonKeyword.isBlank()
                    && (phenomenon == null || !phenomenon.contains(phenomenonKeyword))) {
                continue;
            }
            String swappedSku = f.get("实际更换件号");
            if (swappedSku == null || swappedSku.isBlank()) {
                continue;
            }
            boolean stale = isStale(f.get("结案日期"), ref);
            SourceRef sourceRef = SourceRef.fileCell(
                    segs.stream().filter(s -> Integer.valueOf(s.lineStart()).equals(orderRow.get(woNo)))
                            .map(DocumentSegment::sourceFile).findFirst().orElse("历史工单"),
                    "历史结案工单", orderRow.getOrDefault(woNo, 0), "工单号", woNo);
            hits.add(new RecallHit(woNo, f.get("结案日期"), orderModel, orderSuffix,
                    phenomenon, swappedSku, f.get("取料库位"), stale, sourceRef));
        }

        // 3) 横幅：有历史 → 提示 + 时效标记说明；无历史 → 明确「无同构历史记录」不编造。
        String banner;
        if (!hits.isEmpty()) {
            long staleCount = hits.stream().filter(RecallHit::stale).count();
            banner = "召回 " + hits.size() + " 条同构历史换件记录（只作候选提示，不改变判定结论）"
                    + (staleCount > 0 ? "；其中 " + staleCount + " 条超 " + VALID_YEARS + " 年有效年限，标「历史参考 · 需核实」" : "");
        } else if (sameModelDiffSuffix > 0) {
            banner = "无同构历史记录（后缀不一致）；另有 " + sameModelDiffSuffix
                    + " 条同机型不同后缀的历史记录，仅供参考，不得作为判定依据";
        } else {
            banner = "无同构历史记录";
        }
        return new RecallResult(List.copyOf(hits), banner, sameModelDiffSuffix);
    }

    /** 「字段名：值」/「字段名: 值」切分；不是字段行返回 null。 */
    private static String[] splitField(String text) {
        if (text == null) {
            return null;
        }
        String t = text.trim();
        int colon = t.indexOf('：');
        if (colon < 0) {
            colon = t.indexOf(':');
        }
        if (colon <= 0 || colon > 16) {
            return null;
        }
        return new String[]{t.substring(0, colon).trim(), t.substring(colon + 1).trim()};
    }

    /** 时间衰减：结案日期距参照日超过有效年限 → stale。日期非法 → 保守标 stale（需核实）。 */
    private static boolean isStale(String closedAt, LocalDate reference) {
        if (closedAt == null || closedAt.isBlank()) {
            return true;
        }
        try {
            LocalDate closed = LocalDate.parse(closedAt);
            return reference.getYear() - closed.getYear() > VALID_YEARS
                    || (reference.getYear() - closed.getYear() == VALID_YEARS
                        && reference.getDayOfYear() < closed.getDayOfYear());
        } catch (DateTimeParseException e) {
            return true;
        }
    }
}