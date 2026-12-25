package io.hospital.eqparts.knowledge;

/**
 * 检索域的五类来源（spec.md §10：设备档案 + 厂商手册 + 历史结案工单 +
 * 替代件清单 + 保修条款）。每类分段方式不同（Task 30 细化切段器），
 * 本任务先钉住类型与出处定位。
 */
public enum SourceType {

    /** 设备档案：机型 / 后缀 / 序列号 / 存放位置。 */
    DEVICE_PROFILE("设备档案"),

    /** 厂商手册：按章节切段。 */
    VENDOR_MANUAL("厂商手册"),

    /** 历史结案工单：按字段块切段（实际更换件号 / 取料库位）。 */
    HISTORY_ORDER("历史结案工单"),

    /** 替代件清单：按行切段（候选替代件与兼容备注）。 */
    ALTERNATIVE_LIST("替代件清单"),

    /** 保修条款：按条切段。 */
    WARRANTY_CLAUSE("保修条款");

    private final String zh;

    SourceType(String zh) {
        this.zh = zh;
    }

    public String zh() {
        return zh;
    }
}