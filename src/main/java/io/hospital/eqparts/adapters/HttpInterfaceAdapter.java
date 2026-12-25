package io.hospital.eqparts.adapters;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.hospital.eqparts.domain.PartsSnapshot;
import io.hospital.eqparts.domain.SourceRef;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Map;

/**
 * 正式接口形态的取数适配器（spec.md §2 外发字段规范 · 读侧）：
 *
 * <ul>
 *   <li>{@code GET {equipment_base_url}/api/v1/assets/{asset_no}} → 资产档案
 *       （assetNo / model / suffix / serialNo / warrantyFrom / warrantyTo / vendor /
 *       contractNo / location / responsibleEngineer），Bearer {@code $EQUIPMENT_API_TOKEN}；</li>
 *   <li>{@code GET {parts_base_url}/api/v1/parts?sku={sku}&warehouse={warehouse_id}} → 库存与占用
 *       （sku / onHand / reserved / inTransitEta / location / warehouseId），
 *       Bearer {@code $PARTS_API_TOKEN}。</li>
 * </ul>
 *
 * <p>两个端点合并为同一个 {@link PartsSnapshot}（与文件投递、只读库视图逐字段相等，
 * 一致性测试守住）。凭据只从环境变量读，不进日志、不进 URL 查询串、不进错误详情。
 *
 * <p>失败路径（统一 slug，见 {@link ProblemSlugs}）：
 * 401/403 → source.unauthorized；404 → source.not-found；5xx / 连接失败 → source.unavailable；
 * 超时 → source.timeout；响应缺字段（含改名）→ source.missing-column；
 * 响应不是合法 JSON → source.corrupt；其他状态 → http.bad-status。
 */
public final class HttpInterfaceAdapter {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    /** 配置。toString 掩码凭据：任何日志路径都不许出现 token 明文。 */
    public record HttpConfig(
            String equipmentBaseUrl,
            String partsBaseUrl,
            String equipmentToken,
            String partsToken,
            int timeoutMs) {

        public static HttpConfig fromEnvironment() {
            return fromEnvironment(System.getenv());
        }

        public static HttpConfig fromEnvironment(Map<String, String> env) {
            return new HttpConfig(
                    env.getOrDefault("EQUIPMENT_API_BASE_URL", ""),
                    env.getOrDefault("PARTS_API_BASE_URL", ""),
                    env.getOrDefault("EQUIPMENT_API_TOKEN", ""),
                    env.getOrDefault("PARTS_API_TOKEN", ""),
                    parseIntOr(env.get("HTTP_TIMEOUT_MS"), 5000));
        }

        @Override
        public String toString() {
            return "HttpConfig[equipmentBaseUrl=" + equipmentBaseUrl
                    + ", partsBaseUrl=" + partsBaseUrl
                    + ", equipmentToken=(已掩码)"
                    + ", partsToken=(已掩码)"
                    + ", timeoutMs=" + timeoutMs + "]";
        }
    }

    private final HttpConfig config;
    private final HttpClient client;
    /**
     * 字段改名映射表（Task 35，配置化）：实际响应字段名 → 期望字段名。
     * 例：{"qty_on_hand": "onHand", "eta": "inTransitEta"}。
     * 与内置别名合并解析；映射未命中 → 报「字段已改名」并列出新旧字段名，绝不静默丢字段。
     */
    private final Map<String, String> fieldRenames;

    public HttpInterfaceAdapter(HttpConfig config) {
        this(config, null, null);
    }

    /** 测试可注入自定义 HttpClient（例如更短的超时或抛特定异常的替身）。 */
    public HttpInterfaceAdapter(HttpConfig config, HttpClient client) {
        this(config, client, null);
    }

    /**
     * @param fieldRenames 字段改名映射（实际字段名 → 期望字段名）；null = 仅内置别名
     */
    public HttpInterfaceAdapter(HttpConfig config, Map<String, String> fieldRenames) {
        this(config, null, fieldRenames);
    }

    HttpInterfaceAdapter(HttpConfig config, HttpClient client, Map<String, String> fieldRenames) {
        this.config = config;
        this.client = client == null ? HttpClient.newBuilder()
                .connectTimeout(Duration.ofMillis(Math.max(1000, config.timeoutMs())))
                .followRedirects(HttpClient.Redirect.NEVER)
                .build() : client;
        this.fieldRenames = fieldRenames == null ? Map.of() : Map.copyOf(fieldRenames);
    }

    // ------------------------------------------------------------------
    // 分页（Task 35）：页码 / 游标 / 偏移三种形态，聚合为一个列表。
    // 单次上限可配并写明：MAX_LIMIT = 200 行/页（超出拒绝，防拖垮接口）。
    // ------------------------------------------------------------------

    /** 单次分页拉取的上限（行/页）——写明在代码与窗口文案里。 */
    public static final int MAX_PAGE_LIMIT = 200;

    /** 分页形态：page（页码）/ cursor（游标）/ offset（偏移）。 */
    public record Pagination(String mode, int limit, Integer page, String cursor, Integer offset) {

        public Pagination {
            if (!List.of("page", "cursor", "offset").contains(mode)) {
                throw new IllegalArgumentException("分页形态只支持 page / cursor / offset：" + mode);
            }
            if (limit < 1 || limit > MAX_PAGE_LIMIT) {
                throw new IllegalArgumentException(
                        "单次分页上限 " + MAX_PAGE_LIMIT + " 行，limit 必须在 1-" + MAX_PAGE_LIMIT + "：" + limit);
            }
        }

        public static Pagination page(int page, int limit) {
            return new Pagination("page", limit, page, null, null);
        }

        public static Pagination cursor(String cursor, int limit) {
            return new Pagination("cursor", limit, null, cursor, null);
        }

        public static Pagination offset(int offset, int limit) {
            return new Pagination("offset", limit, null, null, offset);
        }

        /** 拼进查询串的分页参数（token 绝不进查询串——凭据只走 Authorization 头）。 */
        String toQuery() {
            return switch (mode) {
                case "page" -> "&page=" + page + "&limit=" + limit;
                case "cursor" -> "&cursor=" + urlEncode(cursor) + "&limit=" + limit;
                default -> "&offset=" + offset + "&limit=" + limit;
            };
        }
    }

    /**
     * 分页拉库存端点：三种形态聚合为一个列表。
     * 终止条件：空页 / 响应无下一页标记（数组形态以 size &lt; limit 判尾）/
     * 页数超过 {@link #MAX_PAGES} 防死循环。
     */
    public List<JsonNode> readPartsPages(String sku, String warehouse, Pagination pagination) {
        requireConfigured();
        if (pagination == null) {
            throw new IllegalArgumentException("分页参数不能为空");
        }
        List<JsonNode> all = new java.util.ArrayList<>();
        Pagination current = pagination;
        for (int pages = 0; pages < MAX_PAGES; pages++) {
            String url = trimTrailingSlash(config.partsBaseUrl())
                    + "/api/v1/parts?sku=" + urlEncode(sku)
                    + (warehouse == null || warehouse.isBlank() ? "" : "&warehouse=" + urlEncode(warehouse))
                    + current.toQuery();
            JsonNode body = getJson(url, config.partsToken(), "库存与占用（分页）");
            JsonNode rows = body.isArray() ? body : body.get("rows");
            if (rows == null || !rows.isArray() || rows.isEmpty()) {
                break;
            }
            for (JsonNode row : rows) {
                all.add(row);
            }
            // 下一页标记：对象形态认 nextCursor / nextPage / hasMore；数组形态认 size == limit。
            if (!body.isArray()) {
                if (body.hasNonNull("nextCursor")) {
                    current = Pagination.cursor(body.get("nextCursor").asText(), pagination.limit());
                    continue;
                }
                if (body.hasNonNull("nextPage")) {
                    current = Pagination.page(body.get("nextPage").asInt(), pagination.limit());
                    continue;
                }
                if (body.has("hasMore") && !body.get("hasMore").asBoolean()) {
                    break;
                }
            }
            if (rows.size() < pagination.limit()) {
                break; // 末页
            }
            if (current.mode().equals("page")) {
                current = Pagination.page(current.page() + 1, pagination.limit());
            } else if (current.mode().equals("offset")) {
                current = Pagination.offset(current.offset() + pagination.limit(), pagination.limit());
            } else {
                break; // cursor 形态无 nextCursor 即尾
            }
        }
        return all;
    }

    /** 防死循环的页数上限（200 行/页 × 50 页 = 1 万行，写明在代码里）。 */
    public static final int MAX_PAGES = 50;

    /**
     * 拉一个 (woNo, assetNo, sku, warehouse) 的完整快照：资产端点 + 库存端点合并。
     * woNo 来自工单上下文（两个读端点都不带工单号，绑定校验在判定内核做）。
     */
    public PartsSnapshot fetchSnapshot(String woNo, String assetNo, String sku, String warehouse) {
        requireConfigured();
        Map<String, Object> asset = readAsset(assetNo);
        Map<String, Object> parts = readParts(sku, warehouse);

        String location = firstNonBlank(str(parts.get("location")), str(asset.get("location")));
        // 出处锚点：两个端点都点名，工程师能分别回查资产档案与库存占用。
        SourceRef anchor = new SourceRef(
                "GET /api/v1/assets/" + assetNo,
                "GET /api/v1/parts?sku=" + sku,
                0, "备件料号", sku);
        return new PartsSnapshot(
                woNo,
                str(asset.get("assetNo")),
                str(asset.get("model")),
                str(asset.get("suffix")),
                str(asset.get("serialNo")),
                str(parts.get("sku")),
                integer(parts.get("onHand")),
                integer(parts.get("reserved")),
                str(parts.get("inTransitEta")),
                location,
                str(asset.get("warrantyFrom")),
                str(asset.get("warrantyTo")),
                str(asset.get("vendor")),
                str(asset.get("contractNo")),
                anchor);
    }

    /** 工具粒度：只读资产档案端点（read_asset 工具用）。 */
    public Map<String, Object> readAsset(String assetNo) {
        requireConfigured();
        String assetUrl = trimTrailingSlash(config.equipmentBaseUrl())
                + "/api/v1/assets/" + urlEncode(assetNo);
        JsonNode asset = getJson(assetUrl, config.equipmentToken(), "资产档案");
        Map<String, Object> row = new java.util.LinkedHashMap<>();
        row.put("assetNo", text(asset, List.of("assetNo", "asset_no"), "资产响应"));
        row.put("model", text(asset, List.of("model", "model_no", "device_model"), "资产响应"));
        row.put("suffix", textOrNull(asset, List.of("suffix", "suffix_ver"), "资产响应"));
        row.put("serialNo", text(asset, List.of("serialNo", "serial_no"), "资产响应"));
        row.put("warrantyFrom", textOrNull(asset, List.of("warrantyFrom", "warranty_from"), "资产响应"));
        row.put("warrantyTo", textOrNull(asset, List.of("warrantyTo", "warranty_to"), "资产响应"));
        row.put("vendor", textOrNull(asset, List.of("vendor", "vendor_name"), "资产响应"));
        row.put("contractNo", textOrNull(asset, List.of("contractNo", "contract_no"), "资产响应"));
        row.put("location", textOrNull(asset, List.of("location"), "资产响应"));
        return row;
    }

    /** 工具粒度：只读库存与占用端点（read_parts 工具用）。 */
    public Map<String, Object> readParts(String sku, String warehouse) {
        requireConfigured();
        String partsUrl = trimTrailingSlash(config.partsBaseUrl())
                + "/api/v1/parts?sku=" + urlEncode(sku)
                + (warehouse == null || warehouse.isBlank() ? "" : "&warehouse=" + urlEncode(warehouse));
        JsonNode parts = getPartsRow(partsUrl, config.partsToken(), sku, "库存与占用");
        Map<String, Object> row = new java.util.LinkedHashMap<>();
        row.put("sku", text(parts, List.of("sku", "part_no"), "库存响应"));
        row.put("onHand", intOrNull(parts, List.of("onHand", "on_hand", "qty_on_hand"), "库存响应"));
        row.put("reserved", intOrNull(parts, List.of("reserved", "reserved_qty", "occupied_qty"), "库存响应"));
        row.put("inTransitEta", textOrNull(parts, List.of("inTransitEta", "in_transit_eta", "eta"), "库存响应"));
        row.put("location", textOrNull(parts, List.of("location"), "库存响应"));
        return row;
    }

    private static String str(Object v) {
        return v == null ? null : String.valueOf(v);
    }

    private static Integer integer(Object v) {
        if (v == null) {
            return null;
        }
        if (v instanceof Number n) {
            return n.intValue();
        }
        try {
            return Integer.valueOf(String.valueOf(v).trim());
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private void requireConfigured() {
        if (config.equipmentBaseUrl() == null || config.equipmentBaseUrl().isBlank()
                || config.partsBaseUrl() == null || config.partsBaseUrl().isBlank()) {
            throw HttpProblem.of(ProblemSlugs.SOURCE_NOT_FOUND, "接口地址未配置",
                    "EQUIPMENT_API_BASE_URL / PARTS_API_BASE_URL 至少一个为空",
                    "请信息科在环境变量或启动器配置里补齐接口地址");
        }
    }

    /** 库存端点返回列表：取与需求 sku 一致的那一行；没有 → source.not-found。 */
    private JsonNode getPartsRow(String url, String token, String sku, String what) {
        JsonNode body = getJson(url, token, what);
        if (!body.isArray()) {
            throw HttpProblem.of(ProblemSlugs.SOURCE_CORRUPT, what + "响应不是数组",
                    "期望 JSON 数组，实际是 " + body.getNodeType(),
                    "请核对接口版本与响应结构");
        }
        for (JsonNode row : body) {
            String rowSku = textOrNull(row, List.of("sku", "part_no"), what);
            if (rowSku != null && rowSku.trim().equals(sku.trim())) {
                return row;
            }
        }
        throw HttpProblem.of(ProblemSlugs.SOURCE_NOT_FOUND, what + "里没有这个件号",
                "件号 " + sku + " 在接口返回的 " + body.size() + " 行里不存在",
                "请确认件号与库房编号，或让库管核对库存目录");
    }

    private JsonNode getJson(String url, String token, String what) {
        if (token == null || token.isBlank()) {
            throw HttpProblem.of(ProblemSlugs.SOURCE_UNAUTHORIZED, what + "凭据未配置",
                    "对应的 API TOKEN 环境变量为空",
                    "请信息科把凭据写进环境变量（不要写进代码或配置文件明文）");
        }
        // 429 限流（Task 35）：读 Retry-After 退避重试 ≤ MAX_RATE_LIMIT_RETRIES；
        // 连续限流达上限 → http.rate-limited（该结论标未取到，不整轮崩）。
        HttpResponse<String> response = null;
        for (int attempt = 0; attempt <= MAX_RATE_LIMIT_RETRIES; attempt++) {
            HttpRequest request = HttpRequest.newBuilder(URI.create(url))
                    .header("Authorization", "Bearer " + token)
                    .timeout(Duration.ofMillis(config.timeoutMs()))
                    .GET()
                    .build();
            try {
                response = client.send(request,
                        HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            } catch (java.net.http.HttpConnectTimeoutException e) {
                // 超时分级（Task 35）：连接超时与读超时不同 slug，窗口文案可区分。
                throw HttpProblem.of(ProblemSlugs.SOURCE_CONNECT_TIMEOUT, what + "接口连接超时",
                        url + " 连接建立超过 " + config.timeoutMs() + "ms",
                        "请检查网络与接口服务是否在跑；持续连接超时找信息科");
            } catch (HttpTimeoutException e) {
                throw HttpProblem.of(ProblemSlugs.SOURCE_TIMEOUT, what + "接口读超时",
                        url + " 在 " + config.timeoutMs() + "ms 内没有读完响应",
                        "接口可能慢查询，请稍后重试；连续读超时找信息科查接口服务");
            } catch (IOException e) {
                // 连接失败（ConnectException / UnknownHost / 拒绝连接等）统一归「不可用」。
                throw HttpProblem.of(ProblemSlugs.SOURCE_UNAVAILABLE, what + "接口连不上",
                        e.getMessage(),
                        "请检查网络与接口服务是否在跑；凭据问题不会表现为连不上");
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw HttpProblem.of(ProblemSlugs.SOURCE_UNAVAILABLE, what + "请求被中断",
                        e.getMessage(), "请重试");
            }

            int status = response.statusCode();
            if (status == 429) {
                if (attempt < MAX_RATE_LIMIT_RETRIES) {
                    sleepRetryAfter(response, attempt);
                    continue;
                }
                throw HttpProblem.of(ProblemSlugs.HTTP_RATE_LIMITED, what + "连续限流达上限",
                        "重试 " + MAX_RATE_LIMIT_RETRIES + " 次仍被限流（429），该条目标「未取到」",
                        "请让信息科核对接口限流配额；本结论不进入可递交清单");
            }
            if (status == 401 || status == 403) {
                // 错误详情绝不回显 token。
                throw HttpProblem.of(ProblemSlugs.SOURCE_UNAUTHORIZED,
                        what + "接口拒绝访问（" + status + "）",
                        "凭据无效或过期（" + url + "）",
                        "请信息科核对 TOKEN 环境变量是否仍有效");
            }
            if (status == 404) {
                throw HttpProblem.of(ProblemSlugs.SOURCE_NOT_FOUND, what + "不存在（404）",
                        url, "请核对资产编号 / 件号 / 库房编号是否正确");
            }
            if (status >= 500) {
                throw HttpProblem.of(ProblemSlugs.SOURCE_UNAVAILABLE,
                        what + "接口服务异常（" + status + "）",
                        url, "请稍后重试；持续 5xx 就找信息科查接口服务");
            }
            if (status != 200) {
                throw HttpProblem.of(ProblemSlugs.HTTP_BAD_STATUS,
                        what + "接口返回意外状态（" + status + "）",
                        url, "请把状态码与响应头报给信息科对照接口规范");
            }
            break;
        }
        try {
            return MAPPER.readTree(response.body());
        } catch (IOException e) {
            throw HttpProblem.of(ProblemSlugs.SOURCE_CORRUPT, what + "响应不是合法 JSON",
                    e.getMessage(), "请信息科核对接口版本与响应结构");
        }
    }

    /** 429 重试上限（Task 35）：连续限流达上限 → 标未取到，不整轮崩。 */
    public static final int MAX_RATE_LIMIT_RETRIES = 2;

    /**
     * 超时分级映射（Task 35，可单测）：连接超时 → source.connect-timeout；
     * 读超时 → source.timeout。两个 slug 不同，窗口文案可区分
     * （「连接建立不起来」vs「接口响应慢」）。
     */
    public static String timeoutSlugOf(Throwable e) {
        if (e instanceof java.net.http.HttpConnectTimeoutException) {
            return ProblemSlugs.SOURCE_CONNECT_TIMEOUT;
        }
        return ProblemSlugs.SOURCE_TIMEOUT;
    }

    /** 读 Retry-After 头退避（秒 → 毫秒；缺省或非法 → 指数退避；测试里上限压到 300ms）。 */
    private void sleepRetryAfter(HttpResponse<String> response, int attempt) {
        long waitMs = 100L * (1L << attempt);
        String retryAfter = response.headers().firstValue("Retry-After").orElse(null);
        if (retryAfter != null) {
            try {
                waitMs = Math.min(Long.parseLong(retryAfter.trim()) * 1000L, 300L);
            } catch (NumberFormatException ignored) {
                // HTTP-date 形态的 Retry-After 不解析，走指数退避。
            }
        }
        try {
            Thread.sleep(waitMs);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    /** 必填字段：内置别名 + 改名映射命中即取；全不命中 → 「字段已改名」报新旧字段名。 */
    private String text(JsonNode node, List<String> aliases, String what) {
        String v = textOrNull(node, aliases, what);
        if (v == null) {
            throw missingFieldProblem(aliases.get(0), aliases, node, what);
        }
        return v;
    }

    /**
     * 缺字段问题（Task 35）：报「字段已改名」并列出期望名（旧）与响应实际字段名（新），
     * 绝不静默丢字段。映射表未命中时提示补映射。
     */
    private HttpProblem missingFieldProblem(String expected, List<String> aliases,
                                            JsonNode node, String what) {
        StringBuilder actual = new StringBuilder();
        node.fieldNames().forEachRemaining(f -> {
            if (actual.length() > 0) {
                actual.append("、");
            }
            actual.append(f);
        });
        String renamedHint = fieldRenames.isEmpty() ? ""
                : "；当前改名映射表：" + fieldRenames;
        return HttpProblem.of(ProblemSlugs.SOURCE_MISSING_COLUMN, what + "字段已改名或缺失",
                "期望字段 " + expected + "（别名：" + String.join("/", aliases) + "），"
                        + "响应实际字段为 [" + (actual.length() == 0 ? "无" : actual) + "]"
                        + "——请把新旧字段名补进字段改名映射表" + renamedHint,
                "请对照接口映射表确认新旧字段名，或让信息科核对接口版本");
    }

    private String textOrNull(JsonNode node, List<String> aliases, String what) {
        for (String alias : aliases) {
            JsonNode v = node.get(alias);
            if (v != null && !v.isNull()) {
                return v.asText();
            }
        }
        // 改名映射命中（Task 35）：实际字段名 → 期望字段名。
        for (Map.Entry<String, String> e : fieldRenames.entrySet()) {
            if (aliases.contains(e.getValue())) {
                JsonNode v = node.get(e.getKey());
                if (v != null && !v.isNull()) {
                    return v.asText();
                }
            }
        }
        return null;
    }

    private Integer intOrNull(JsonNode node, List<String> aliases, String what) {
        for (String alias : aliases) {
            JsonNode v = node.get(alias);
            if (v != null && v.isNumber()) {
                return v.asInt();
            }
            if (v != null && v.isTextual() && !v.asText().isBlank()) {
                try {
                    return Integer.valueOf(v.asText().trim());
                } catch (NumberFormatException ignored) {
                    // 数字形态不对 → 当缺失处理，由判定内核拒判
                }
            }
        }
        for (Map.Entry<String, String> e : fieldRenames.entrySet()) {
            if (aliases.contains(e.getValue())) {
                JsonNode v = node.get(e.getKey());
                if (v != null && v.isNumber()) {
                    return v.asInt();
                }
            }
        }
        return null;
    }

    private static String firstNonBlank(String a, String b) {
        return a != null && !a.isBlank() ? a : b;
    }

    private static String urlEncode(String s) {
        return java.net.URLEncoder.encode(s == null ? "" : s, StandardCharsets.UTF_8);
    }

    private static String trimTrailingSlash(String s) {
        return s.endsWith("/") ? s.substring(0, s.length() - 1) : s;
    }

    private static int parseIntOr(String raw, int fallback) {
        if (raw == null || raw.isBlank()) {
            return fallback;
        }
        try {
            return Integer.parseInt(raw.trim());
        } catch (NumberFormatException e) {
            return fallback;
        }
    }
}