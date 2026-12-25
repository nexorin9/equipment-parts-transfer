package io.hospital.eqparts.binding;

import io.hospital.eqparts.domain.PartsSnapshot;
import io.hospital.eqparts.domain.SourceRef;

import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;

/**
 * 在途 ETA 解析与「现取 / 等在途 / 需替代件」决策（Task 20，binding v6）。
 *
 * <p>把「有货 / 没货但在途」变成现场能当场回答的一个问题，决策结论机器可读
 * （{@link Decision}）且带依据字段：
 *
 * <ul>
 *   <li>可用量 ≥ 需求 → {@code TAKE_NOW}（现取）；</li>
 *   <li>可用量不足但有在途且最早 ETA 在可等天数（{@value #WAITABLE_DAYS} 天）内 →
 *       {@code WAIT_IN_TRANSIT}（等在途）；</li>
 *   <li>无可用且无在途 → {@code NEED_SUBSTITUTE}（需替代件，转 Task 17 兼容判定）；</li>
 *   <li>ETA 缺失或格式非法 → {@code ETA_INVALID} 并说明「在途单缺到货日期」；</li>
 *   <li>在途但超出可等天数 → {@code NEED_SUBSTITUTE}（等不起，找替代件）；</li>
 *   <li>有库存但被占满/不够且无在途 → {@code STOCK_REJECT}（firm 拒判）。</li>
 * </ul>
 *
 * <p>多条在途记录取**最早** ETA；同一 SKU 出现冲突 ETA 时**并列展示**，
 * 不擅自取一个（依据字段里点名冲突）。
 *
 * <p>库存决策与拒判的分界（金标准口径）：在库 > 0 但被占满/不够 → firm 拒判
 * （件在库里，只是这一单拿不到）；在库 = 0 且无在途 → NEED_SUBSTITUTE
 * （件完全不在视野里，唯一出路是替代件选型）。
 */
public final class TransitDecider {

    /** 可等天数：最早 ETA 距故障日 ≤ 14 天才值得等在途。 */
    public static final int WAITABLE_DAYS = 14;

    public enum Decision {
        TAKE_NOW("现取"),
        WAIT_IN_TRANSIT("等在途"),
        NEED_SUBSTITUTE("需替代件"),
        ETA_INVALID("在途单缺到货日期"),
        STOCK_REJECT("库存拒判"),
        NOT_APPLICABLE("不适用");

        private final String zh;

        Decision(String zh) {
            this.zh = zh;
        }

        public String zh() {
            return zh;
        }
    }

    /**
     * @param decision 机器可读决策
     * @param detail   工程师能看懂的结论
     * @param basis    依据字段（数量 / ETA / 天数 / 冲突说明）
     * @param refs     决策出处（在途 ETA 行等）
     * @param etas     解析出的在途 ETA（含冲突并列）
     */
    public record Result(
            Decision decision,
            String detail,
            List<String> basis,
            List<SourceRef> refs,
            List<String> etas) {

        public static Result notApplicable(String why) {
            return new Result(Decision.NOT_APPLICABLE, why, List.of(why), List.of(), List.of());
        }
    }

    private TransitDecider() {
    }

    /** 在库/占用齐全时的完整决策入口（判定内核与报告共用）。 */
    public static Result computeStockDecision(PartsSnapshot row, int demandQty, LocalDate asOf) {
        if (row.onHand() == null || row.reserved() == null) {
            return Result.notApplicable("数量字段缺失，走缺字段拒判路径，库存决策不适用");
        }
        if (row.onHand() < 0) {
            return Result.notApplicable("在库量为负数，脏数据拒判优先");
        }
        int available = row.onHand() - row.reserved();
        if (available >= demandQty) {
            return takeNow(available, demandQty, row);
        }
        return decideInsufficient(row.onHand(), available, demandQty, row.inTransitEta(), asOf, row);
    }

    private static Result takeNow(int available, int demandQty, PartsSnapshot row) {
        List<String> basis = new ArrayList<>();
        basis.add("可用量 " + available + " ≥ 需求 " + demandQty);
        if (row.location() != null && !row.location().isBlank()) {
            basis.add("库位 " + row.location());
        }
        List<SourceRef> refs = List.of(row.sourceRef().at("在库量", String.valueOf(row.onHand())),
                row.sourceRef().at("已占用", String.valueOf(row.reserved())));
        return new Result(Decision.TAKE_NOW,
                "可用 " + available + " 件够这一单要的 " + demandQty + " 件，现取即可",
                basis, refs, List.of());
    }

    /**
     * 可用量不足时的在途决策。
     *
     * @param onHand 在库量（区分「被占满」与「完全无货」）
     */
    public static Result decideInsufficient(int onHand, int available, int demandQty,
                                            String inTransitEtaRaw, LocalDate asOf, PartsSnapshot row) {
        LocalDate reference = asOf == null ? LocalDate.now() : asOf;
        List<SourceRef> qtyRefs = row == null ? List.of()
                : List.of(row.sourceRef().at("在库量", String.valueOf(onHand)),
                        row.sourceRef().at("已占用", String.valueOf(row.reserved() == null
                                ? "?" : String.valueOf(row.reserved()))));

        // 1) 解析 ETA：合法 / 非法分开。
        List<LocalDate> valid = new ArrayList<>();
        List<String> invalid = new ArrayList<>();
        List<String> raws = splitEtas(inTransitEtaRaw);
        for (String raw : raws) {
            LocalDate parsed = parseDate(raw);
            if (parsed == null) {
                invalid.add(raw);
            } else {
                valid.add(parsed);
            }
        }
        if (valid.isEmpty() && !invalid.isEmpty()) {
            return new Result(Decision.ETA_INVALID,
                    "在途单缺到货日期（格式非法：" + String.join("、", invalid) + "），无法判断能否等到，需人工核对在途单",
                    List.of("ETA 非法：" + String.join("、", invalid)), qtyRefs, invalid);
        }

        // 2) 无在途：有库存被占满/不够 → firm 拒判；完全无货 → 需替代件。
        if (valid.isEmpty()) {
            if (onHand > 0) {
                return new Result(Decision.STOCK_REJECT,
                        "可用 " + available + " 件不够 " + demandQty + " 件且无在途到货",
                        List.of("可用量 " + available + " < 需求 " + demandQty, "无在途"),
                        qtyRefs, List.of());
            }
            return new Result(Decision.NEED_SUBSTITUTE,
                    "在库为零且无在途到货，唯一出路是替代件选型（转兼容判定）",
                    List.of("在库量 0", "无在途"), qtyRefs, List.of());
        }

        // 3) 有在途：取最早 ETA；冲突 ETA 并列展示。
        LocalDate earliest = valid.stream().min(LocalDate::compareTo).orElseThrow();
        LinkedHashSet<String> distinct = new LinkedHashSet<>();
        for (LocalDate d : valid) {
            distinct.add(d.toString());
        }
        boolean conflicting = distinct.size() > 1;
        long days = ChronoUnit.DAYS.between(reference, earliest);

        List<String> basis = new ArrayList<>();
        basis.add("最早在途 ETA " + earliest + "（距故障日 " + days + " 天）");
        if (conflicting) {
            basis.add("同一件号出现冲突 ETA，并列展示不擅自取一：" + String.join("、", distinct));
        }
        for (String v : invalid) {
            basis.add("另有非法 ETA 未采信：" + v);
        }

        if (days <= WAITABLE_DAYS) {
            return new Result(Decision.WAIT_IN_TRANSIT,
                    "可用 " + available + " 件不够 " + demandQty + " 件，但在途最早 " + earliest
                            + " 到货（" + days + " 天 ≤ 可等 " + WAITABLE_DAYS + " 天），可等在途"
                            + (conflicting ? "；注意：存在冲突 ETA，需人工核对在途单" : ""),
                    basis, qtyRefs, List.copyOf(distinct));
        }
        return new Result(Decision.NEED_SUBSTITUTE,
                "可用 " + available + " 件不够 " + demandQty + " 件，在途最早也要 " + earliest
                        + "（" + days + " 天 > 可等 " + WAITABLE_DAYS + " 天），等不起，转替代件选型",
                basis, qtyRefs, List.copyOf(distinct));
    }

    /** 在途字段可能含多条记录（分号/逗号分隔）：拆开逐条解析。 */
    static List<String> splitEtas(String raw) {
        List<String> out = new ArrayList<>();
        if (raw == null || raw.isBlank()) {
            return out;
        }
        for (String part : raw.split("[;；,，]")) {
            String t = part.trim();
            if (!t.isEmpty()) {
                out.add(t);
            }
        }
        return out;
    }

    private static LocalDate parseDate(String raw) {
        if (raw == null || raw.isBlank()) {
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
}