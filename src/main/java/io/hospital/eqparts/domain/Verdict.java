package io.hospital.eqparts.domain;

/** 判定三值。「判不出」是一等结果，不是失败。 */
public enum Verdict {

    /** 绑定与库存判定都通过，可进调拨单草稿（仍需人工逐条勾选）。 */
    ACCEPT("通过"),

    /** 有明确依据判为不可用（资产不符、件号脏值、可用量为零等）。 */
    REJECT("不可用"),

    /** 关键依据不足或存在歧义，必须人工处理，不得静默取默认值。 */
    UNRESOLVED("待人工");

    private final String zh;

    Verdict(String zh) {
        this.zh = zh;
    }

    public String zh() {
        return zh;
    }

    /** 只有通过且已逐条确认的条目才允许进入写回清单。 */
    public boolean blocksSubmit() {
        return this != ACCEPT;
    }
}
