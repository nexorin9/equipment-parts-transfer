package io.hospital.eqparts.adapters;

/**
 * 统一的错误形状。
 *
 * <p>三种取数形态（文件 / 接口 / 只读库视图）遇到同一种失败时，
 * 必须给出同一个 {@code problemSlug}，窗口才能用一张文案表把错态讲清楚。
 */
public class HttpProblem extends RuntimeException {

    private final String problemSlug;
    private final String title;
    private final String detail;
    private final String hint;

    public HttpProblem(String problemSlug, String title, String detail, String hint) {
        super(problemSlug + " · " + title + (detail == null ? "" : " · " + detail));
        this.problemSlug = problemSlug;
        this.title = title;
        // detail 永不为 null：窗口文案与错误扫描可以安全地读它（ConnectException
        // 等 getMessage() 可能为 null 的场景在此兜底）。
        this.detail = detail == null ? "" : detail;
        this.hint = hint;
    }

    public static HttpProblem of(String problemSlug, String title, String detail, String hint) {
        return new HttpProblem(problemSlug, title, detail, hint);
    }

    public String problemSlug() {
        return problemSlug;
    }

    public String title() {
        return title;
    }

    public String detail() {
        return detail;
    }

    /** 可操作建议：下一步该找谁、该改什么。 */
    public String hint() {
        return hint;
    }
}
