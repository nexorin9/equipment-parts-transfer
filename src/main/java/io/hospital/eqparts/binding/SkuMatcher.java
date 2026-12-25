package io.hospital.eqparts.binding;

import io.hospital.eqparts.domain.PartsSnapshot;
import io.hospital.eqparts.domain.TextNormalizer;

import java.util.ArrayList;
import java.util.List;

/**
 * 料号匹配：把工单需求上的件号，落到导出表里的某一行。
 *
 * <p>匹配结果分五档，其中「前导零丢失」单独一档 —— 需求件号 {@code 0088001}
 * 在导出里变成 {@code 88001} 时，数字对得上，但这份数据不可信，
 * 必须报出来让人重新导出，不能悄悄当成同一个件号。
 */
public final class SkuMatcher {

    public enum Kind {
        /** 完全一致。 */
        EXACT,
        /** 去掉前导零后一致 —— 导出把件号列当成了数字。 */
        EXACT_BUT_DIRTY,
        /** 前缀匹配（导出写的是规格前缀而不是完整件号）。 */
        PREFIX,
        /** 命中多于一行 —— 判不出，人工选型。 */
        AMBIGUOUS,
        /** 没命中。 */
        NONE
    }

    public record Match(Kind kind, PartsSnapshot hit, List<PartsSnapshot> candidates) {

        public boolean found() {
            return kind == Kind.EXACT || kind == Kind.EXACT_BUT_DIRTY || kind == Kind.PREFIX;
        }
    }

    private SkuMatcher() {
    }

    public static Match match(String demandSku, List<PartsSnapshot> snapshots) {
        String demand = TextNormalizer.normalize(demandSku);
        if (demand == null || demand.isEmpty()) {
            return new Match(Kind.NONE, null, List.of());
        }

        List<PartsSnapshot> exact = new ArrayList<>();
        for (PartsSnapshot s : snapshots) {
            if (demand.equals(TextNormalizer.normalize(s.sku()))) {
                exact.add(s);
            }
        }
        if (exact.size() == 1) {
            return new Match(Kind.EXACT, exact.get(0), exact);
        }
        if (exact.size() > 1) {
            return new Match(Kind.AMBIGUOUS, null, exact);
        }

        String demandStripped = TextNormalizer.stripLeadingZeros(demand);
        List<PartsSnapshot> dirty = new ArrayList<>();
        for (PartsSnapshot s : snapshots) {
            String row = TextNormalizer.normalize(s.sku());
            if (row != null && !row.isEmpty()
                    && demandStripped.equals(TextNormalizer.stripLeadingZeros(row))) {
                dirty.add(s);
            }
        }
        if (dirty.size() == 1) {
            return new Match(Kind.EXACT_BUT_DIRTY, dirty.get(0), dirty);
        }
        if (dirty.size() > 1) {
            return new Match(Kind.AMBIGUOUS, null, dirty);
        }

        List<PartsSnapshot> prefix = new ArrayList<>();
        for (PartsSnapshot s : snapshots) {
            String row = TextNormalizer.normalize(s.sku());
            if (row == null || row.isEmpty()) {
                continue;
            }
            if (row.startsWith(demand) || demand.startsWith(row)) {
                prefix.add(s);
            }
        }
        if (prefix.size() == 1) {
            return new Match(Kind.PREFIX, prefix.get(0), prefix);
        }
        if (prefix.size() > 1) {
            return new Match(Kind.AMBIGUOUS, null, prefix);
        }
        return new Match(Kind.NONE, null, List.of());
    }
}
