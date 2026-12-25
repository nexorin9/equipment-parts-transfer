package io.hospital.eqparts.binding;

import io.hospital.eqparts.domain.PartsSnapshot;
import io.hospital.eqparts.domain.SourceRef;
import io.hospital.eqparts.domain.TextNormalizer;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * 等价件去重合并 + 候选排序（Task 23，binding v9）。
 *
 * <p>候选集里常有同物异名（同一件号不同描述 / 同规格不同包装单位写法），
 * 不去重工程师要面对十几行重复候选；排序必须可复现，否则复盘时对不上。
 *
 * <p>件号规范化：去空格、全角转半角（TextNormalizer）、大小写归一、
 * 包装单位换算（BOX↔盒、EA/PCE/PCS↔支 —— 同一单位的异文写法）。
 * **仅前缀相同不判同物**（0088005 与 0088005-S 是不同件）。
 *
 * <p>合并纪律：只有「同一等价键下出现 ≥2 种不同原始写法」才合并
 * （写法差异 = 同物异名）；原始写法完全相同的行**不合并**——
 * 那是同件号在不同库位/批次的独立库存行，地点信息必须保留给工程师选型。
 *
 * <p>排序键（全序，可复现）：确定性证据强度（几路来源佐证）→ 库存可用量 →
 * 保修覆盖（保内 > 临界 > 保外 > 未知）→ 到货速度（最早 ETA 升序，无在途最后）
 * → 件号字典序兜底。每条候选带排序理由落盘。
 */
public final class EquivalentMerger {

    /** 包装单位异文映射（同一单位的两种写法 → 同一规范token）。 */
    private static final Map<String, String> UNIT_SYNONYMS = Map.of(
            "BOX", "盒",
            "EA", "支",
            "PCE", "支",
            "PCS", "支");

    /** 保修覆盖档位（排序用）：保内 > 临界 > 保外 > 未知。 */
    private static int warrantyRank(String warrantyState) {
        if (warrantyState == null) {
            return 0;
        }
        return switch (warrantyState) {
            case "保内" -> 3;
            case "临界" -> 2;
            case "保外" -> 1;
            default -> 0;
        };
    }

    /**
     * 一个合并后的候选：等价键 + 代表件号 + 全部行与出处（不丢）+ 排序理由。
     */
    public record MergedGroup(
            String equivalenceKey,
            String representativeSku,
            List<String> rawVariants,
            List<PartsSnapshot> rows,
            List<SourceRef> sourceRefs,
            int evidenceStrength,
            Integer availableQty,
            String warrantyState,
            String earliestEta,
            String sortReason) {
    }

    private EquivalentMerger() {
    }

    /**
     * 件号等价键：去空格、全角转半角、大写归一、包装单位异文统一。
     * 仅单位 token 换算，不动件号主体与前缀后缀（同前缀不同物 → 键不同）。
     */
    public static String equivalenceKey(String sku) {
        String normalized = TextNormalizer.normalize(sku);
        if (normalized == null) {
            return "";
        }
        String upper = normalized.toUpperCase(Locale.ROOT).replaceAll("\\s+", "");
        StringBuilder out = new StringBuilder();
        String[] tokens = upper.split("[-_/]");
        for (int i = 0; i < tokens.length; i++) {
            if (i > 0) {
                out.append('-');
            }
            out.append(UNIT_SYNONYMS.getOrDefault(tokens[i], tokens[i]));
        }
        return out.toString();
    }

    /**
     * 合并 + 全序排序。
     *
     * @param rows             候选行（如同件号多行 / 前缀命中多行）
     * @param evidenceBySku    各件号的佐证来源数（三源核对在场时 = 来源路数；缺省 1）
     * @param warrantyResolver 保修档位解析（保内/临界/保外；null = 按行字段粗判）
     */
    public static List<MergedGroup> mergeAndSort(List<PartsSnapshot> rows,
                                                 Map<String, Integer> evidenceBySku,
                                                 java.util.function.Function<PartsSnapshot, String> warrantyResolver) {
        // 1) 按等价键分组（保持输入序，稳定）。
        Map<String, List<PartsSnapshot>> byKey = new LinkedHashMap<>();
        for (PartsSnapshot r : rows) {
            byKey.computeIfAbsent(equivalenceKey(r.sku()), k -> new ArrayList<>()).add(r);
        }

        List<MergedGroup> groups = new ArrayList<>();
        for (Map.Entry<String, List<PartsSnapshot>> e : byKey.entrySet()) {
            List<PartsSnapshot> groupRows = e.getValue();
            List<String> variants = groupRows.stream()
                    .map(r -> r.sku() == null ? "" : r.sku().trim())
                    .distinct().toList();
            // 合并纪律：≥2 种不同原始写法才合并；单一写法（同件号不同库位）保留各行。
            if (variants.size() >= 2) {
                groups.add(buildGroup(e.getKey(), groupRows, true, evidenceBySku, warrantyResolver));
            } else {
                for (PartsSnapshot r : groupRows) {
                    groups.add(buildGroup(equivalenceKey(r.sku()), List.of(r), false,
                            evidenceBySku, warrantyResolver));
                }
            }
        }

        // 2) 全序排序：证据强度 → 可用量 → 保修 → 到货 → 件号字典序兜底。
        //    注意：链式比较器里 .reversed() 只作用于首个比较器；降序键用组件级
        //    reverseOrder / 取负实现，避免反转整条链。
        groups.sort(Comparator
                .comparingInt((MergedGroup g) -> g.evidenceStrength()).reversed()
                .thenComparing(g -> g.availableQty() == null ? Integer.MIN_VALUE : g.availableQty(),
                        Comparator.reverseOrder())
                .thenComparingInt(g -> -warrantyRank(g.warrantyState()))
                .thenComparing(g -> g.earliestEta() == null || g.earliestEta().isBlank()
                        ? "9999-99-99" : g.earliestEta())
                .thenComparing(MergedGroup::representativeSku));

        // 3) 排序理由随候选落盘。
        List<MergedGroup> withReasons = new ArrayList<>();
        for (MergedGroup g : groups) {
            withReasons.add(withSortReason(g));
        }
        return withReasons;
    }

    private static MergedGroup buildGroup(String key, List<PartsSnapshot> rows, boolean merged,
                                          Map<String, Integer> evidenceBySku,
                                          java.util.function.Function<PartsSnapshot, String> warrantyResolver) {
        List<SourceRef> refs = new ArrayList<>();
        for (PartsSnapshot r : rows) {
            refs.add(r.sourceRef());
        }
        String representative = rows.get(0).sku();
        int evidence = evidenceBySku == null ? 1
                : evidenceBySku.getOrDefault(equivalenceKey(representative), 1);
        Integer available = null;
        for (PartsSnapshot r : rows) {
            Integer av = r.availableQty();
            if (av != null && (available == null || av > available)) {
                available = av;
            }
        }
        String eta = null;
        for (PartsSnapshot r : rows) {
            if (r.inTransitEta() != null && !r.inTransitEta().isBlank()
                    && (eta == null || r.inTransitEta().compareTo(eta) < 0)) {
                eta = r.inTransitEta();
            }
        }
        String warranty = null;
        if (warrantyResolver != null) {
            warranty = warrantyResolver.apply(rows.get(0));
        } else if (rows.get(0).warrantyTo() != null && !rows.get(0).warrantyTo().isBlank()) {
            warranty = "保内";
        }
        return new MergedGroup(key, representative,
                rows.stream().map(r -> r.sku() == null ? "" : r.sku().trim()).distinct().toList(),
                List.copyOf(rows), List.copyOf(refs), evidence, available, warranty, eta,
                merged ? "写法异名合并（" + rows.size() + " 行）" : "独立库存行");
    }

    private static MergedGroup withSortReason(MergedGroup g) {
        StringBuilder reason = new StringBuilder();
        reason.append("证据强度 ").append(g.evidenceStrength()).append(" 路");
        reason.append(" → 可用 ").append(g.availableQty() == null ? "缺" : g.availableQty()).append(" 件");
        reason.append(" → 保修 ").append(g.warrantyState() == null ? "未知" : g.warrantyState());
        reason.append(" → 到货 ").append(g.earliestEta() == null || g.earliestEta().isBlank()
                ? "无在途" : g.earliestEta());
        reason.append("（同键以件号字典序兜底，同输入必得同序）");
        return new MergedGroup(g.equivalenceKey(), g.representativeSku(), g.rawVariants(),
                g.rows(), g.sourceRefs(), g.evidenceStrength(), g.availableQty(),
                g.warrantyState(), g.earliestEta(), reason.toString());
    }
}