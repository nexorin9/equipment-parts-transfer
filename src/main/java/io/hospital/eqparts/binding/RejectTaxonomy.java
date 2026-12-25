package io.hospital.eqparts.binding;

import io.hospital.eqparts.domain.ReasonCode;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 拒判原因分类学（Task 22，binding v8）。
 *
 * <p>拒判是本产品的核心语义，必须能被读懂、被分类、被统计，而不是一句「无法判定」。
 * 每个拒判码归入一个分类族，带：**中文原因 + 处置建议（下一步该找谁）+ 责任岗位 +
 * 窗口文案**（映射到窗口提示，不使用研发黑话）。
 *
 * <p>多码并存的优先级（{@link #PRIORITY}）：**缺字段优先于歧义**，
 * 同一条件下只报首要原因 —— 判定内核每条结论只产出一个 ReasonCode，
 * 本分类学给出它属于哪族、该找谁、窗口怎么说。
 */
public final class RejectTaxonomy {

    /**
     * 分类族条目。
     *
     * @param category     族名（机器可读）
     * @param categoryZh   族中文名
     * @param reasonCode   判定内核拒判码
     * @param reasonZh     中文原因（给工程师看）
     * @param handlingHint 处置建议：下一步该找谁、该改什么
     * @param owner        责任岗位
     * @param windowLabel  窗口提示文案（不用研发黑话）
     */
    public record Entry(
            String category,
            String categoryZh,
            String reasonCode,
            String reasonZh,
            String handlingHint,
            String owner,
            String windowLabel) {
    }

    /** 多码并存优先级：缺字段 > 绑定不符 > 歧义 > 脏数据 > 三源冲突 > 无库存 > ETA > 兼容 > 保修 > 取数失败 > 在途。 */
    public static final List<String> PRIORITY = List.of(
            "MISSING_FIELD", "BINDING_MISMATCH", "AMBIGUOUS", "DIRTY_DATA",
            "STOCK_CONFLICT", "NO_STOCK", "ETA_INVALID", "UNVERIFIED_COMPAT",
            "WARRANTY_UNKNOWN", "TOOL_FAILED", "IN_TRANSIT");

    private static final Map<ReasonCode, Entry> TABLE = build();

    private RejectTaxonomy() {
    }

    private static Map<ReasonCode, Entry> build() {
        Map<ReasonCode, Entry> m = new LinkedHashMap<>();
        // 缺字段（优先级最高：缺字段优先于歧义）
        m.put(ReasonCode.MISSING_ON_HAND, new Entry("MISSING_FIELD", "缺字段",
                "MISSING_ON_HAND", "在库量为空",
                "该行没有在库数，无法判断能不能调拨，请库管补齐后重新导出",
                "库管", "缺字段：请库管补齐后重导"));
        m.put(ReasonCode.RESERVED_MISSING, new Entry("MISSING_FIELD", "缺字段",
                "RESERVED_MISSING", "库存系统未维护占用量",
                "不得把在库数当可用数，请库管维护占用量后重新导出",
                "库管", "缺字段：占用量未维护，请库管补齐"));
        // 绑定不符
        m.put(ReasonCode.ASSET_MISMATCH, new Entry("BINDING_MISMATCH", "绑定不符",
                "ASSET_MISMATCH", "资产编号与工单不符",
                "该库存行指向另一台设备，请核对是否串号或借用未销账",
                "工程师", "信息对不上：请核对设备与工单"));
        m.put(ReasonCode.WO_MISMATCH, new Entry("BINDING_MISMATCH", "绑定不符",
                "WO_MISMATCH", "工单号与库存行不符",
                "该库存行挂在另一张工单下，请核对导出归属，不得跨工单调拨",
                "工程师", "信息对不上：请核对工单归属"));
        m.put(ReasonCode.SERIAL_MISMATCH, new Entry("BINDING_MISMATCH", "绑定不符",
                "SERIAL_MISMATCH", "序列号与工单不符",
                "该库存行的设备与工单设备不是同一台，请核对设备台账",
                "工程师", "信息对不上：请核对设备台账"));
        m.put(ReasonCode.MODEL_SUFFIX_MISMATCH, new Entry("BINDING_MISMATCH", "绑定不符",
                "MODEL_SUFFIX_MISMATCH", "机型后缀与工单不符",
                "同型号不同后缀不可直接换件，请人工选型",
                "工程师", "信息对不上：后缀不一致请人工选型"));
        // 歧义
        m.put(ReasonCode.AMBIGUOUS_SKU, new Entry("AMBIGUOUS", "歧义多候选",
                "AMBIGUOUS_SKU", "件号候选多于一个",
                "请人工选型，不得默认取第一条",
                "备件管理员", "多个候选：请人工选型"));
        // 脏数据
        m.put(ReasonCode.SKU_LEADING_ZERO_LOST, new Entry("DIRTY_DATA", "脏数据",
                "SKU_LEADING_ZERO_LOST", "件号前导零丢失",
                "请库管把导出模板的件号列设为文本格式后重新导出，本条暂不采信",
                "库管", "数据异常：件号格式问题，请库管重导"));
        m.put(ReasonCode.DIRTY_ON_HAND, new Entry("DIRTY_DATA", "脏数据",
                "DIRTY_ON_HAND", "在库量为负数",
                "该行数据异常，请库管核对后再导",
                "库管", "数据异常：请库管核对"));
        m.put(ReasonCode.DIRTY_RESERVED, new Entry("DIRTY_DATA", "脏数据",
                "DIRTY_RESERVED", "库存占用异常",
                "占用量为负或大于在库量，请库管核对后再导；本条不进入可递交清单",
                "库管", "数据异常：占用量不对，请库管核对"));
        // 三源冲突
        m.put(ReasonCode.STOCK_CONFLICT, new Entry("STOCK_CONFLICT", "三源冲突",
                "STOCK_CONFLICT", "三源库存占用不一致",
                "并列两套数字与来源定位，请库管/信息科核对哪路权威；冲突件不进可递交清单",
                "库管 / 信息科", "库存数字不一致：请核对哪路权威"));
        // 无库存
        m.put(ReasonCode.NO_AVAILABLE_QTY, new Entry("NO_STOCK", "无库存",
                "NO_AVAILABLE_QTY", "可用量为零",
                "在库件已全部被其他工单占用，请改用替代件或等在途到货",
                "备件管理员", "无货可用：请考虑替代件或在途"));
        m.put(ReasonCode.INSUFFICIENT_QTY, new Entry("NO_STOCK", "无库存",
                "INSUFFICIENT_QTY", "可用量不够这一单",
                "该库位可用量少于本次需求量，请拆单调拨或换一个库位",
                "备件管理员", "数量不够：请拆单或换库位"));
        m.put(ReasonCode.NEED_SUBSTITUTE, new Entry("NO_STOCK", "无库存",
                "NEED_SUBSTITUTE", "无货无在途，需替代件选型",
                "在库为零且无在途到货，唯一出路是替代件选型；请备件管理员核对厂商目录或历年换件记录",
                "备件管理员", "无货无在途：请选替代件"));
        m.put(ReasonCode.SKU_NOT_FOUND, new Entry("NO_STOCK", "无库存",
                "SKU_NOT_FOUND", "导出里没有这个件号",
                "请确认导出是否覆盖本工单的需求件",
                "库管", "没有这个件号：请确认导出范围"));
        // ETA
        m.put(ReasonCode.ETA_INVALID, new Entry("ETA_INVALID", "在途日期非法",
                "ETA_INVALID", "在途单缺到货日期",
                "ETA 缺失或格式非法，无法判断能否等到，请人工核对在途单",
                "备件管理员", "在途单缺到货日期：请核对在途单"));
        // 替代件兼容
        m.put(ReasonCode.UNVERIFIED_COMPAT, new Entry("UNVERIFIED_COMPAT", "兼容证据不足",
                "UNVERIFIED_COMPAT", "替代件兼容证据不足",
                "需人工选型：请备件管理员核对厂商目录或历年换件记录，不得默认取第一条",
                "备件管理员", "兼容证据不足：请人工选型"));
        m.put(ReasonCode.INCOMPATIBLE, new Entry("UNVERIFIED_COMPAT", "兼容证据不足",
                "INCOMPATIBLE", "替代件有装不上/返修反例",
                "该替代件不得使用，请备件管理员重新选型",
                "备件管理员", "该替代件装不上过：请重新选型"));
        // 保修
        m.put(ReasonCode.WARRANTY_RANGE_MISSING, new Entry("WARRANTY_UNKNOWN", "保修判不了",
                "WARRANTY_RANGE_MISSING", "保修起止缺失",
                "保内保外判不了，请人工核对合同；本条结论不自动写回",
                "医学装备科", "保修判不了：请人工核对合同"));
        // 取数失败
        m.put(ReasonCode.NOT_FETCHED, new Entry("TOOL_FAILED", "取数失败",
                "NOT_FETCHED", "工具失败未取到",
                "取数工具失败（超时 / 服务异常），本条标「未取到」，绝不编造数值；请稍后重试或换路径",
                "信息科", "取数失败：请稍后重试或找信息科"));
        // 在途可等
        m.put(ReasonCode.WAIT_IN_TRANSIT, new Entry("IN_TRANSIT", "在途可等",
                "WAIT_IN_TRANSIT", "库存不够但在途可等",
                "在途最早到货日在可等天数内；能等就等到货后递交，不能等转替代件选型",
                "工程师", "在途可等：请决定等不等"));
        // 非拒判码也登记（窗口文案用）
        m.put(ReasonCode.BINDING_CONFIRMED, new Entry("ACCEPTED", "通过",
                "BINDING_CONFIRMED", "设备与工单对得上，库存也够",
                "可勾选后递交调拨单",
                "工程师", "可用"));
        return Map.copyOf(m);
    }

    public static Entry forReason(ReasonCode code) {
        Entry entry = TABLE.get(code);
        if (entry == null) {
            throw new IllegalArgumentException("拒判码未登记分类学：" + code);
        }
        return entry;
    }

    public static String categoryOf(ReasonCode code) {
        return forReason(code).category();
    }

    public static int priorityOf(ReasonCode code) {
        int idx = PRIORITY.indexOf(categoryOf(code));
        return idx < 0 ? PRIORITY.size() : idx;
    }

    /** 多码并存时取首要原因：优先级序号最小者（缺字段优先于歧义）。 */
    public static ReasonCode primary(ReasonCode... codes) {
        ReasonCode best = null;
        for (ReasonCode c : codes) {
            if (best == null || priorityOf(c) < priorityOf(best)) {
                best = c;
            }
        }
        return best;
    }

    /** 窗口提示文案（分类族 → 中文，不用研发黑话）。 */
    public static String windowLabel(String category) {
        for (Entry e : TABLE.values()) {
            if (e.category().equals(category)) {
                return e.windowLabel();
            }
        }
        return "请人工处理";
    }

    /** 全表（按优先级排序）：报告与窗口文案表共用。 */
    public static List<Entry> allSorted() {
        List<Entry> all = new ArrayList<>(TABLE.values());
        all.sort((a, b) -> Integer.compare(
                PRIORITY.indexOf(a.category()), PRIORITY.indexOf(b.category())));
        return all;
    }

    public static int size() {
        return TABLE.size();
    }
}