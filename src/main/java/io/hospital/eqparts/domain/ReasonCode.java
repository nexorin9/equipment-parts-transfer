package io.hospital.eqparts.domain;

/**
 * 判定原因码。每码带一句中文原因与一句处置建议（下一步该找谁、该改什么）。
 *
 * <p>这里是给工程师看的语言，不是研发黑话；完整的拒判分类学在后续任务里补齐，
 * 本任务先把竖切路径上真实出现的几类落到位。
 */
public enum ReasonCode {

    BINDING_CONFIRMED(
            "设备与工单对得上，库存也够",
            "可勾选后递交调拨单"),

    SKU_LEADING_ZERO_LOST(
            "件号前导零丢失",
            "请库管把导出模板的件号列设为文本格式后重新导出，本条暂不采信"),

    MISSING_ON_HAND(
            "在库量为空",
            "该行没有在库数，无法判断能不能调拨，请库管补齐"),

    RESERVED_MISSING(
            "库存系统未维护占用量",
            "不得把在库数当可用数，请库管维护占用量后重新导出"),

    DIRTY_ON_HAND(
            "在库量为负数",
            "该行数据异常，请库管核对后再导"),

    ASSET_MISMATCH(
            "资产编号与工单不符",
            "该库存行指向另一台设备，请核对是否串号或借用未销账"),

    WO_MISMATCH(
            "工单号与库存行不符",
            "该库存行挂在另一张工单下，请核对导出归属，不得跨工单调拨"),

    SERIAL_MISMATCH(
            "序列号与工单不符",
            "该库存行的设备与工单设备不是同一台，请核对设备台账"),

    MODEL_SUFFIX_MISMATCH(
            "机型后缀与工单不符",
            "同型号不同后缀不可直接换件，请人工选型"),

    NO_AVAILABLE_QTY(
            "可用量为零",
            "在库件已全部被其他工单占用，请改用替代件或等在途到货"),

    INSUFFICIENT_QTY(
            "可用量不够这一单",
            "该库位可用量少于本次需求量，请拆单调拨或换一个库位"),

    SKU_NOT_FOUND(
            "导出里没有这个件号",
            "请确认导出是否覆盖本工单的需求件"),

    AMBIGUOUS_SKU(
            "件号候选多于一个",
            "请人工选型，不得默认取第一条"),

    WARRANTY_RANGE_MISSING(
            "保修起止缺失",
            "保内保外判不了，请人工核对合同；本条结论不自动写回"),

    NOT_FETCHED(
            "工具失败未取到",
            "取数工具失败（超时 / 服务异常），本条标「未取到」，绝不编造数值；请稍后重试或换路径"),

    UNVERIFIED_COMPAT(
            "替代件兼容证据不足",
            "需人工选型：请备件管理员核对厂商目录或历年换件记录，不得默认取第一条"),

    INCOMPATIBLE(
            "替代件有装不上/返修反例",
            "该替代件不得使用，请备件管理员重新选型"),

    STOCK_CONFLICT(
            "三源库存占用不一致",
            "并列两套数字与来源定位，请库管/信息科核对哪路权威；冲突件不进可递交清单"),

    DIRTY_RESERVED(
            "库存占用异常",
            "占用量为负或大于在库量，请库管核对后再导；本条不进入可递交清单"),

    ETA_INVALID(
            "在途单缺到货日期",
            "ETA 缺失或格式非法，无法判断能否等到，请人工核对在途单"),

    NEED_SUBSTITUTE(
            "无货无在途，需替代件选型",
            "在库为零且无在途到货，唯一出路是替代件选型；请备件管理员核对厂商目录或历年换件记录"),

    WAIT_IN_TRANSIT(
            "库存不够但在途可等",
            "在途最早到货日在可等天数内；能等就等到货后递交，不能等转替代件选型");

    private final String zh;
    private final String hint;

    ReasonCode(String zh, String hint) {
        this.zh = zh;
        this.hint = hint;
    }

    public String zh() {
        return zh;
    }

    public String hint() {
        return hint;
    }
}
