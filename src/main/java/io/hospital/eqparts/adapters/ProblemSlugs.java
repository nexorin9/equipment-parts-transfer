package io.hospital.eqparts.adapters;

/**
 * 统一错误分类学（problemSlug 真源）。
 *
 * <p>三种取数形态（文件投递 / 正式接口 / 只读库视图）遇到**同一种失败**时，
 * 必须给出同一个 slug —— 窗口才能用一张文案表把错态讲清楚，
 * 运维才能跨形态对账（spec.md §11 错误归一）。
 *
 * <p>跨形态共享的 slug：
 * <table border="1">
 *   <tr><th>slug</th><th>文件形态</th><th>接口形态</th><th>库视图形态</th></tr>
 *   <tr><td>{@link #SOURCE_NOT_FOUND}</td><td>文件不存在</td><td>404 资产/库存不存在</td><td>视图不存在</td></tr>
 *   <tr><td>{@link #SOURCE_MISSING_COLUMN}</td><td>缺列</td><td>响应缺字段（含改名）</td><td>视图缺列（含改名）</td></tr>
 *   <tr><td>{@link #SOURCE_CORRUPT}</td><td>损坏 / 编码错</td><td>响应不是合法 JSON</td><td>库文件损坏 / 驱动失败</td></tr>
 *   <tr><td>{@link #SOURCE_UNAUTHORIZED}</td><td>—</td><td>401 / 403</td><td>只读账号无权限</td></tr>
 *   <tr><td>{@link #SOURCE_UNAVAILABLE}</td><td>—</td><td>连接失败 / 5xx</td><td>连不上实例</td></tr>
 *   <tr><td>{@link #SOURCE_TIMEOUT}</td><td>—</td><td>连接 / 读超时（Task 35 分级）</td><td>查询超时</td></tr>
 *   <tr><td>{@link #SOURCE_EMPTY}</td><td>空工作簿 / 空 CSV</td><td>—</td><td>—</td></tr>
 * </table>
 *
 * <p>形态特有 slug（无跨形态对应物）：
 * {@link #FILE_HEADER_NOT_FOUND}、{@link #HTTP_BAD_STATUS}、{@link #HTTP_RATE_LIMITED}（Task 35）、
 * {@link #DB_QUERY_FAILED}。
 */
public final class ProblemSlugs {

    // 跨形态共享
    public static final String SOURCE_NOT_FOUND = "source.not-found";
    public static final String SOURCE_MISSING_COLUMN = "source.missing-column";
    public static final String SOURCE_CORRUPT = "source.corrupt";
    public static final String SOURCE_UNAUTHORIZED = "source.unauthorized";
    public static final String SOURCE_UNAVAILABLE = "source.unavailable";
    public static final String SOURCE_TIMEOUT = "source.timeout";
    /** 连接超时（Task 35 超时分级）：与读超时 source.timeout 区分，窗口文案可辨。 */
    public static final String SOURCE_CONNECT_TIMEOUT = "source.connect-timeout";
    public static final String SOURCE_EMPTY = "source.empty";

    // 形态特有
    public static final String FILE_HEADER_NOT_FOUND = "file.header-not-found";
    public static final String HTTP_BAD_STATUS = "http.bad-status";
    public static final String HTTP_RATE_LIMITED = "http.rate-limited";
    public static final String DB_QUERY_FAILED = "db.query-failed";

    private ProblemSlugs() {
    }
}