package io.hospital.eqparts.binding;

import io.hospital.eqparts.domain.PartsSnapshot;
import io.hospital.eqparts.domain.SourceRef;

import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;

/**
 * 保修归属判定（Task 18，binding v4，spec.md §6 R4 / §13 待确认清单）。
 *
 * <p>保修区间是 spec 中唯一没有官方依据的规则（经验推断 · 待医学装备科核定），
 * 本判定做成**区间 + 三档 + 置信度 + 成本区间**，而不是一句结论：
 *
 * <ul>
 *   <li>保内：故障日 ∈ [warrantyFrom, warrantyTo] 且剩余 > {@value #CRITICAL_DAYS} 天，
 *       置信度高；</li>
 *   <li>临界：故障日在区间内但剩余 ≤ {@value #CRITICAL_DAYS} 天，置信度中
 *       （马上到期，领用口径要快确认）；</li>
 *   <li>保外：故障日在区间外，置信度低 —— 保外成本只给**区间**，
 *       标明取数来源并标「估算 · 供人工参考」；没有目录价/领用历史就不给，不编造；</li>
 *   <li>判不了：区间缺失 / 厂商不匹配 / 故障日缺失或非法 → UNDETERMINED 并点名缺哪个字段。</li>
 * </ul>
 *
 * <p>与 spec §13 联动：口径核定前，保修结论一律不自动写回
 * （{@link WarrantyPolicy} 的可写回清单恒空，只进人工确认清单）。
 */
public final class WarrantyEvaluator {

    /** 临界档阈值：剩余 ≤ 30 天标「临界」。 */
    public static final int CRITICAL_DAYS = 30;

    public enum Tier {
        IN_WARRANTY("保内"),
        CRITICAL("临界"),
        OUT_OF_WARRANTY("保外"),
        UNDETERMINED("保修判不了");

        private final String zh;

        Tier(String zh) {
            this.zh = zh;
        }

        public String zh() {
            return zh;
        }
    }

    /** 保外成本区间：低~高 + 取数来源 + 「估算 · 供人工参考」标注。 */
    public record CostRange(String low, String high, String source, String note) {
    }

    public record Result(
            Tier tier,
            String detail,
            Integer remainingDays,
            String confidence,
            List<String> missingFields,
            List<SourceRef> refs,
            CostRange costRange) {
    }

    private WarrantyEvaluator() {
    }

    /**
     * @param insuredVendors 承保厂商白名单（可空 = 只查 vendor 是否缺失；
     *                       非空时 vendor 不在名单 → 判不了并点名「厂商不匹配」）
     * @param costRange      保外成本区间数据（可空 = 不给区间，不编造）
     */
    public static Result evaluate(String faultDateRaw, PartsSnapshot row,
                                  List<String> insuredVendors, CostRange costRange) {
        List<SourceRef> refs = new ArrayList<>();
        refs.add(row.sourceRef().at("保修起", row.warrantyFrom()));
        refs.add(row.sourceRef().at("保修止", row.warrantyTo()));
        refs.add(row.sourceRef().at("承保厂商", row.vendor()));

        // 1) 区间缺失 → 点名缺哪个字段。
        List<String> missing = new ArrayList<>();
        if (isBlank(row.warrantyFrom())) {
            missing.add("warrantyFrom");
        }
        if (isBlank(row.warrantyTo())) {
            missing.add("warrantyTo");
        }
        if (!missing.isEmpty()) {
            return new Result(Tier.UNDETERMINED,
                    "第 " + row.sourceRef().row() + " 行没有保修起止（缺 "
                            + String.join("、", missing) + "），保内保外判不了，需人工核对合同",
                    null, "低（依据不足）", missing, refs, null);
        }

        // 2) 厂商缺失或不匹配 → 判不了。
        if (isBlank(row.vendor())) {
            return new Result(Tier.UNDETERMINED,
                    "第 " + row.sourceRef().row() + " 行没有承保厂商，无法确认是否在保",
                    null, "低（依据不足）", List.of("vendor"), refs, null);
        }
        if (insuredVendors != null && !insuredVendors.isEmpty()
                && insuredVendors.stream().noneMatch(v -> v.equals(row.vendor()))) {
            return new Result(Tier.UNDETERMINED,
                    "第 " + row.sourceRef().row() + " 行承保厂商「" + row.vendor()
                            + "」不在合同承保名单（" + String.join("、", insuredVendors) + "），厂商不匹配，判不了",
                    null, "低（厂商不匹配）", List.of("vendor"), refs, null);
        }

        // 3) 故障日缺失或非法 → 判不了。
        LocalDate fault = parseDate(faultDateRaw);
        if (fault == null) {
            return new Result(Tier.UNDETERMINED,
                    "工单没有故障日期（或缺失/非法），无法判断故障发生时是否在保",
                    null, "低（依据不足）", List.of("faultDate"), refs, null);
        }
        LocalDate from = parseDate(row.warrantyFrom());
        LocalDate to = parseDate(row.warrantyTo());
        if (from == null || to == null) {
            return new Result(Tier.UNDETERMINED,
                    "第 " + row.sourceRef().row() + " 行的保修起止不是合法日期",
                    null, "低（日期非法）", List.of("warrantyFrom", "warrantyTo"), refs, null);
        }

        long remaining = ChronoUnit.DAYS.between(fault, to);

        // 4) 保外：区间 + 置信度低 + 成本区间（有数据才给）。
        if (fault.isBefore(from) || fault.isAfter(to)) {
            String costNote = costRange == null
                    ? "无目录价/领用历史数据，成本区间不给（不编造）"
                    : "成本区间 " + costRange.low() + "~" + costRange.high()
                            + "（" + costRange.source() + "）· " + costRange.note();
            return new Result(Tier.OUT_OF_WARRANTY,
                    "故障日 " + fault + " 不在保修区间 " + row.warrantyFrom() + " ~ " + row.warrantyTo()
                            + " 内，属保外；" + costNote,
                    (int) remaining, "低（保外成本为估算 · 供人工参考）", List.of(), refs, costRange);
        }

        // 5) 临界：剩余 ≤ 30 天。
        if (remaining <= CRITICAL_DAYS) {
            return new Result(Tier.CRITICAL,
                    "故障日 " + fault + " 在保修区间内，但距保修截止仅剩 " + remaining
                            + " 天（≤ " + CRITICAL_DAYS + " 天，临界），领用口径需尽快人工确认",
                    (int) remaining, "中（临界）", List.of(), refs, null);
        }

        // 6) 保内。
        return new Result(Tier.IN_WARRANTY,
                "故障日 " + fault + " 落在保修区间 " + row.warrantyFrom() + " ~ " + row.warrantyTo()
                        + " 内（剩余 " + remaining + " 天），属保内",
                (int) remaining, "高（区间内）", List.of(), refs, null);
    }

    /** 保外成本区间：按备件目录价与历史领用均价给出，标明取数来源。 */
    public static CostRange estimateCost(Double catalogPrice, List<Double> historyPickPrices) {
        if (catalogPrice == null && (historyPickPrices == null || historyPickPrices.isEmpty())) {
            return null; // 没数据就不给区间，不编造
        }
        double base = catalogPrice != null ? catalogPrice
                : historyPickPrices.stream().mapToDouble(Double::doubleValue).average().orElse(0);
        double low = Math.round(base * 0.8 * 100) / 100.0;
        double high = Math.round(base * 1.2 * 100) / 100.0;
        StringBuilder source = new StringBuilder();
        if (catalogPrice != null) {
            source.append("备件目录价 ").append(catalogPrice).append(" 元");
        }
        if (historyPickPrices != null && !historyPickPrices.isEmpty()) {
            double avg = Math.round(historyPickPrices.stream()
                    .mapToDouble(Double::doubleValue).average().orElse(0) * 10) / 10.0;
            if (source.length() > 0) {
                source.append(" · ");
            }
            source.append("历史领用均价 ").append(avg).append(" 元（")
                    .append(historyPickPrices.size()).append(" 例）");
        }
        return new CostRange(String.valueOf(low), String.valueOf(high),
                source.toString(), "估算 · 供人工参考");
    }

    private static LocalDate parseDate(String raw) {
        if (isBlank(raw)) {
            return null;
        }
        String t = raw.trim();
        if (t.contains(" ")) {
            t = t.split(" ")[0];
        }
        try {
            return LocalDate.parse(t);
        } catch (DateTimeParseException e) {
            return null;
        }
    }

    private static boolean isBlank(String s) {
        return s == null || s.trim().isEmpty();
    }
}