package io.hospital.eqparts.shell;

import io.hospital.eqparts.adapters.HttpProblem;
import io.hospital.eqparts.adapters.ProblemSlugs;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;

/**
 * 工单轮询器（Task 12，spec.md §9 常驻职责）：轮询 ITSM 待办工单队列，
 * 托盘角标数字来自真实轮询结果。
 *
 * <p>收尾顺序纪律（spec.md §11 desktop-shell 行：SseConnectionMetrics 单个 doFinally
 * 保证计数最后递减）：
 * <ul>
 *   <li>{@code activePolls} 计数在 **finally 里最后递减**——任何异常路径都不会漏减；</li>
 *   <li>{@link #stop()} 先停轮询（shutdown + awaitTermination），再允许关存储；
 *       Main 的关闭钩子按此顺序执行。</li>
 * </ul>
 *
 * <p>轮询失败不静默：最后一次失败映射为 {@link ProblemSlugs} 统一形状，
 * 工作台错态按 slug 映射中文文案 + 重试入口。
 */
public final class WorkOrderPoller {

    private static final DateTimeFormatter STAMP = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");

    public record PendingOrder(String woNo, String assetNo, String model, String state, String createdAt) {
    }

    /**
     * @param ok          本轮轮询是否成功
     * @param orders      待办工单（成功时）
     * @param problemSlug 失败时的统一错误形状（成功时 null）
     * @param title       失败标题
     * @param detail      失败详情
     * @param hint        可操作建议
     * @param at          轮询时间
     */
    public record PollStatus(
            boolean ok,
            List<PendingOrder> orders,
            String problemSlug,
            String title,
            String detail,
            String hint,
            String at) {

        public static PollStatus empty() {
            return new PollStatus(true, List.of(), null, null, null, null,
                    LocalDateTime.now().format(STAMP));
        }

        public static PollStatus error(HttpProblem problem) {
            return new PollStatus(false, List.of(), problem.problemSlug(), problem.title(),
                    problem.detail(), problem.hint(), LocalDateTime.now().format(STAMP));
        }
    }

    private final String itsmBaseUrl;
    private final String itsmToken;
    private final HttpClient client;
    private final Consumer<PollStatus> onUpdate;

    private ScheduledExecutorService scheduler;
    private volatile boolean running;
    private volatile PollStatus last;
    private final AtomicInteger activePolls = new AtomicInteger();

    public WorkOrderPoller(String itsmBaseUrl, String itsmToken) {
        this(itsmBaseUrl, itsmToken, null);
    }

    public WorkOrderPoller(String itsmBaseUrl, String itsmToken, Consumer<PollStatus> onUpdate) {
        this.itsmBaseUrl = itsmBaseUrl;
        this.itsmToken = itsmToken;
        this.onUpdate = onUpdate;
        this.client = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(3))
                .followRedirects(HttpClient.Redirect.NEVER)
                .build();
        // 未配置时首屏错态立即可见（窗口按 slug 映射中文文案 + 重试入口），
        // 而不是假装「轮询成功但没有待办」。
        this.last = (itsmBaseUrl == null || itsmBaseUrl.isBlank()
                || itsmToken == null || itsmToken.isBlank())
                ? PollStatus.error(HttpProblem.of(ProblemSlugs.SOURCE_NOT_FOUND,
                        "ITSM 待办队列未配置",
                        "ITSM_API_BASE_URL / ITSM_API_TOKEN 为空，无法轮询待办工单",
                        "请信息科在环境变量或启动器配置里补齐 ITSM 地址与只读凭据；"
                                + "未配置时工作台仍可用文件投递形态发起需求"))
                : PollStatus.empty();
    }

    /** 启动周期轮询。 */
    public void start(long intervalMs) {
        if (running) {
            return;
        }
        running = true;
        scheduler = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "eqparts-poller");
            t.setDaemon(true);
            return t;
        });
        scheduler.scheduleWithFixedDelay(this::pollSafely, 0, Math.max(1000, intervalMs),
                TimeUnit.MILLISECONDS);
    }

    private void pollSafely() {
        try {
            pollNow();
        } catch (RuntimeException e) {
            // 轮询器永不因单次失败死掉（调度线程捕获后继续下一轮）。
            publish(PollStatus.error(HttpProblem.of(ProblemSlugs.DB_QUERY_FAILED,
                    "工单轮询异常", e.getMessage(), "请稍后重试或检查 ITSM 配置")));
        }
    }

    /** 立即轮询一次（测试与工作台「重试」入口用）；失败落统一错误形状。 */
    public PollStatus pollNow() {
        activePolls.incrementAndGet();
        try {
            if (itsmBaseUrl == null || itsmBaseUrl.isBlank()
                    || itsmToken == null || itsmToken.isBlank()) {
                PollStatus status = PollStatus.error(HttpProblem.of(
                        ProblemSlugs.SOURCE_NOT_FOUND, "ITSM 待办队列未配置",
                        "ITSM_API_BASE_URL / ITSM_API_TOKEN 为空，无法轮询待办工单",
                        "请信息科在环境变量或启动器配置里补齐 ITSM 地址与只读凭据；"
                                + "未配置时工作台仍可用文件投递形态发起需求"));
                publish(status);
                return status;
            }
            String url = (itsmBaseUrl.endsWith("/") ? itsmBaseUrl : itsmBaseUrl + "/")
                    + "api/v1/work-orders?state=pending";
            HttpRequest request = HttpRequest.newBuilder(URI.create(url))
                    .header("Authorization", "Bearer " + itsmToken)
                    .timeout(Duration.ofSeconds(5))
                    .GET()
                    .build();
            HttpResponse<String> response = client.send(request,
                    HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            int status = response.statusCode();
            if (status == 401 || status == 403) {
                PollStatus err = PollStatus.error(HttpProblem.of(ProblemSlugs.SOURCE_UNAUTHORIZED,
                        "ITSM 拒绝访问（" + status + "）", "待办队列凭据无效或过期",
                        "请信息科核对 ITSM_API_TOKEN 环境变量"));
                publish(err);
                return err;
            }
            if (status >= 500) {
                PollStatus err = PollStatus.error(HttpProblem.of(ProblemSlugs.SOURCE_UNAVAILABLE,
                        "ITSM 服务异常（" + status + "）", url,
                        "请稍后重试；持续 5xx 找信息科查接口服务"));
                publish(err);
                return err;
            }
            if (status != 200) {
                PollStatus err = PollStatus.error(HttpProblem.of(ProblemSlugs.HTTP_BAD_STATUS,
                        "ITSM 返回意外状态（" + status + "）", url,
                        "请把状态码报给信息科对照接口规范"));
                publish(err);
                return err;
            }
            List<PendingOrder> orders = parseOrders(response.body());
            PollStatus ok = new PollStatus(true, orders, null, null, null, null,
                    LocalDateTime.now().format(STAMP));
            publish(ok);
            return ok;
        } catch (HttpTimeoutException e) {
            PollStatus err = PollStatus.error(HttpProblem.of(ProblemSlugs.SOURCE_TIMEOUT,
                    "ITSM 待办队列超时", "5 秒内没有响应",
                    "请稍后重试；持续超时请信息科查网络与接口服务"));
            publish(err);
            return err;
        } catch (Exception e) {
            PollStatus err = PollStatus.error(HttpProblem.of(ProblemSlugs.SOURCE_UNAVAILABLE,
                    "ITSM 待办队列连不上", e.getMessage(),
                    "请检查网络与 ITSM 服务是否在跑；持续失败请联系信息科"));
            publish(err);
            return err;
        } finally {
            // 收尾顺序纪律：计数在 finally 最后递减，异常路径不漏减。
            activePolls.decrementAndGet();
        }
    }

    private List<PendingOrder> parseOrders(String body) {
        List<PendingOrder> orders = new ArrayList<>();
        try {
            com.fasterxml.jackson.databind.JsonNode root =
                    new com.fasterxml.jackson.databind.ObjectMapper().readTree(body);
            com.fasterxml.jackson.databind.JsonNode array = root.isArray() ? root : root.get("orders");
            if (array != null && array.isArray()) {
                for (com.fasterxml.jackson.databind.JsonNode o : array) {
                    orders.add(new PendingOrder(
                            o.hasNonNull("woNo") ? o.get("woNo").asText() : "",
                            o.hasNonNull("assetNo") ? o.get("assetNo").asText() : "",
                            o.hasNonNull("model") ? o.get("model").asText() : "",
                            o.hasNonNull("state") ? o.get("state").asText() : "pending",
                            o.hasNonNull("createdAt") ? o.get("createdAt").asText() : ""));
                }
            }
        } catch (Exception e) {
            throw HttpProblem.of(ProblemSlugs.SOURCE_CORRUPT, "待办队列响应不是合法 JSON",
                    e.getMessage(), "请信息科核对接口版本与响应结构");
        }
        return orders;
    }

    private void publish(PollStatus status) {
        last = status;
        if (onUpdate != null) {
            onUpdate.accept(status);
        }
    }

    public PollStatus status() {
        return last;
    }

    public int activePolls() {
        return activePolls.get();
    }

    public boolean isRunning() {
        return running;
    }

    /** 停止轮询：先停调度、等在途轮询结束，计数归零后才允许关存储。 */
    public void stop() {
        running = false;
        if (scheduler != null) {
            scheduler.shutdown();
            try {
                if (!scheduler.awaitTermination(6, TimeUnit.SECONDS)) {
                    scheduler.shutdownNow();
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                scheduler.shutdownNow();
            }
        }
    }
}