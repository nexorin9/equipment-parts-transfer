package io.hospital.eqparts.domain;

/**
 * 逐条确认状态（R6 写回闸门的输入，spec.md §5「确认 / 回写」维度）。
 *
 * <p>只有全部条目为 {@link #CONFIRMED} 才允许外发；
 * 保外条目另需成本二次确认（{@code costConfirmed}，见 SubmitGateEvaluator）。
 */
public enum ConfirmState {

    /** 还没勾。 */
    PENDING("待确认"),

    /** 工程师已逐条勾选确认。 */
    CONFIRMED("已确认"),

    /** 工程师明确否决该条。 */
    REJECTED("已否决");

    private final String zh;

    ConfirmState(String zh) {
        this.zh = zh;
    }

    public String zh() {
        return zh;
    }
}