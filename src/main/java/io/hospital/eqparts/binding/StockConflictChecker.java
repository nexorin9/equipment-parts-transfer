package io.hospital.eqparts.binding;

import java.util.ArrayList;
import java.util.List;

/**
 * 库存占用三源交叉核对与冲突消解（Task 19，binding v5）。
 *
 * <p>占用量在 HTTP 接口、只读库视图、文件投递三路可能不一致 —— 这是本项目
 * 最容易出错、也最影响递交正确性的接缝（spec.md §6 R5：API 与库视图两源不一致 → 拒判）。
 *
 * <p>消解纪律：
 * <ul>
 *   <li>**接口优先于库视图**（权威源优先），文件投递为补充；</li>
 *   <li>权威两源（api / dbView）冲突 → 该件 UNRESOLVED 并列两套数字与来源定位，
 *       待人工核对；冲突件**不进可递交条目清单**；</li>
 *   <li>脏占用：reserved 为负或大于 onHand（或在库为负）→ 判脏数据拒判，
 *       提示「库存占用异常，请库管核对」；权威源脏 → 直接拒判，
 *       仅补充源脏 → 并列数字待人工；</li>
 *   <li>差异明细落到字段级：哪一源、多少、差多少 + 取数时间 + 定位（行号或视图列）。</li>
 * </ul>
 */
public final class StockConflictChecker {

    /** 权威优先级：接口 > 库视图 > 文件投递。 */
    public static final List<String> AUTHORITY_ORDER = List.of("api", "dbView", "file");

    /**
     * 一路读数。
     *
     * @param source      api / dbView / file
     * @param onHand      在库量（null = 该路没取到）
     * @param reserved    占用量（null = 该路没取到）
     * @param retrievedAt 取数时间
     * @param locator     定位（行号 / 视图列 / 接口字段）
     */
    public record StockReading(
            String source,
            Integer onHand,
            Integer reserved,
            String retrievedAt,
            String locator) {

        public boolean dirty() {
            if (reserved == null || onHand == null) {
                return false; // 缺失走判定内核的缺字段拒判，不在这里重复
            }
            return reserved < 0 || reserved > onHand || onHand < 0;
        }

        public String dirtyReason() {
            if (reserved != null && reserved < 0) {
                return "占用量为负数 " + reserved;
            }
            if (reserved != null && onHand != null && reserved > onHand) {
                return "占用量 " + reserved + " 大于在库量 " + onHand;
            }
            if (onHand != null && onHand < 0) {
                return "在库量为负数 " + onHand;
            }
            return "";
        }
    }

    /**
     * @param consistent    权威两源是否一致
     * @param dirty         是否脏占用
     * @param dirtySource   脏在哪一路
     * @param authoritative 权威读数（按优先级取第一个在场的）
     * @param diffs         字段级差异明细（哪一源、多少、差多少 + 定位）
     */
    public record ConflictReport(
            String sku,
            String warehouse,
            boolean consistent,
            boolean dirty,
            String dirtySource,
            StockReading authoritative,
            List<String> diffs) {
    }

    private StockConflictChecker() {
    }

    /** 三源比对：先脏检查，再权威两源逐字段比对，最后落差异明细。 */
    public static ConflictReport compare(String sku, String warehouse, List<StockReading> readings) {
        List<StockReading> ordered = new ArrayList<>();
        for (String source : AUTHORITY_ORDER) {
            for (StockReading r : readings) {
                if (source.equals(r.source())) {
                    ordered.add(r);
                }
            }
        }
        List<String> diffs = new ArrayList<>();

        // 1) 脏占用检查（任一路）。
        StockReading dirtyReading = null;
        for (StockReading r : ordered) {
            if (r.dirty()) {
                dirtyReading = r;
                diffs.add("脏占用（" + r.source() + "·" + r.locator() + "·" + r.retrievedAt() + "）："
                        + r.dirtyReason());
                break;
            }
        }

        // 2) 权威两源（api / dbView）逐字段比对。
        StockReading api = findBySource(ordered, "api");
        StockReading dbView = findBySource(ordered, "dbView");
        boolean consistent = true;
        if (api != null && dbView != null) {
            if (!intEquals(api.onHand(), dbView.onHand())) {
                consistent = false;
                diffs.add("在库量不一致：接口 " + fmt(api.onHand(), api.locator(), api.retrievedAt())
                        + " vs 库视图 " + fmt(dbView.onHand(), dbView.locator(), dbView.retrievedAt())
                        + "（差 " + diff(api.onHand(), dbView.onHand()) + "）");
            }
            if (!intEquals(api.reserved(), dbView.reserved())) {
                consistent = false;
                diffs.add("占用量不一致：接口 " + fmt(api.reserved(), api.locator(), api.retrievedAt())
                        + " vs 库视图 " + fmt(dbView.reserved(), dbView.locator(), dbView.retrievedAt())
                        + "（差 " + diff(api.reserved(), dbView.reserved()) + "）");
            }
        }

        // 3) 文件投递为补充：与权威源's差异只记明细，不单独触发 UNRESOLVED。
        StockReading file = findBySource(ordered, "file");
        StockReading authority = api != null ? api : (dbView != null ? dbView : file);
        if (file != null && authority != null && authority != file) {
            if (!intEquals(file.onHand(), authority.onHand())
                    || !intEquals(file.reserved(), authority.reserved())) {
                diffs.add("文件投递与权威源不一致（补充差异）：文件 "
                        + fmt(file.onHand(), file.locator(), file.retrievedAt()) + "/"
                        + fmt(file.reserved(), file.locator(), file.retrievedAt())
                        + " vs 权威 " + fmt(authority.onHand(), authority.locator(), authority.retrievedAt())
                        + "/" + fmt(authority.reserved(), authority.locator(), authority.retrievedAt()));
            }
        }

        return new ConflictReport(sku, warehouse, consistent,
                dirtyReading != null,
                dirtyReading == null ? null : dirtyReading.source(),
                authority, List.copyOf(diffs));
    }

    private static StockReading findBySource(List<StockReading> ordered, String source) {
        for (StockReading r : ordered) {
            if (source.equals(r.source())) {
                return r;
            }
        }
        return null;
    }

    private static boolean intEquals(Integer a, Integer b) {
        return a == null ? b == null : a.equals(b);
    }

    private static String diff(Integer a, Integer b) {
        if (a == null || b == null) {
            return "缺失 vs 有值";
        }
        return String.valueOf(Math.abs(a - b));
    }

    private static String fmt(Integer v, String locator, String retrievedAt) {
        return (v == null ? "缺" : String.valueOf(v)) + "（" + locator + "·" + retrievedAt + "）";
    }
}