package io.hospital.eqparts.gateway;

import com.fasterxml.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * 模型调用审计（Task 10 基础版；Task 33 加配额聚合与降级次数统计）。
 *
 * <p>每轮一条：traceId / threadId / model / endpointHost / keyPresent /
 * promptTokens / completionTokens / latencyMs / toolCalls / finishReason /
 * degraded / failureDetail / at。**成功与失败都记**；
 * 审计内容绝不落 API key 明文（keyPresent 只记存在性）。
 */
public final class ModelCallAudit {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final DateTimeFormatter STAMP = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");

    public record CallEntry(
            String traceId,
            String threadId,
            String model,
            String endpointHost,
            boolean keyPresent,
            /** 密钥零落盘（Task 33）：只记存在性 + 指纹前 4 位，绝不记明文。 */
            String keyFingerprint,
            int promptTokens,
            int completionTokens,
            long latencyMs,
            List<String> toolCalls,
            String finishReason,
            boolean degraded,
            String failureDetail,
            int attempts,
            String at) {
    }

    private final List<CallEntry> entries = new ArrayList<>();
    /** 降级影响的结论条数（Task 33）：SemanticBridge 降级时累计。 */
    private final java.util.concurrent.atomic.AtomicInteger degradedAffectedConclusions =
            new java.util.concurrent.atomic.AtomicInteger();

    public synchronized void record(ModelGateway.ModelCallResult result,
                                    ModelGatewayConfig config, String threadId) {
        entries.add(new CallEntry(
                result.traceId(),
                threadId,
                config.model(),
                hostOf(config.baseUrl()),
                config.apiKey() != null && !config.apiKey().isBlank(),
                config.keyFingerprint(),
                result.promptTokens(),
                result.completionTokens(),
                result.latencyMs(),
                result.toolCalls().stream().map(ModelGateway.ToolCall::name).toList(),
                result.finishReason(),
                result.degraded(),
                result.failureDetail(),
                result.attempts(),
                LocalDateTime.now().format(STAMP)));
    }

    public synchronized List<CallEntry> entries() {
        return List.copyOf(entries);
    }

    public synchronized int count() {
        return entries.size();
    }

    /** 降级次数（模型不可达走确定性通道的次数，Task 33 统计口径）。 */
    public synchronized long degradedCount() {
        return entries.stream().filter(CallEntry::degraded).count();
    }

    /** 记降级影响的结论条数（Task 33）：SemanticBridge 降级时调用。 */
    public void recordDegradedImpact(int affectedConclusions) {
        degradedAffectedConclusions.addAndGet(affectedConclusions);
    }

    /** 降级影响的结论条数累计。 */
    public synchronized long degradedAffectedConclusions() {
        return degradedAffectedConclusions.get();
    }

    /**
     * 配额统计（Task 33）：按日与按线程聚合 token 与调用次数 + 降级统计。
     * 落 reports/model-usage.json（writeUsageReport）。纯函数：同输入同输出
     * （at 时间戳按条目原值分组，不注入当前时间）。
     */
    public synchronized Map<String, Object> usageReport() {
        Map<String, Object> byDay = new java.util.LinkedHashMap<>();
        Map<String, Object> byThread = new java.util.LinkedHashMap<>();
        long totalPrompt = 0, totalCompletion = 0, totalCalls = 0, totalDegraded = 0;
        for (CallEntry e : entries()) {
            String day = e.at() == null || e.at().length() < 10 ? "unknown" : e.at().substring(0, 10);
            aggregate(byDay, day, e);
            aggregate(byThread, e.threadId() == null ? "unknown" : e.threadId(), e);
            totalPrompt += e.promptTokens();
            totalCompletion += e.completionTokens();
            totalCalls++;
            if (e.degraded()) {
                totalDegraded++;
            }
        }
        Map<String, Object> totals = new java.util.LinkedHashMap<>();
        totals.put("calls", totalCalls);
        totals.put("promptTokens", totalPrompt);
        totals.put("completionTokens", totalCompletion);
        totals.put("totalTokens", totalPrompt + totalCompletion);
        totals.put("degradedCount", totalDegraded);
        totals.put("degradedAffectedConclusions", degradedAffectedConclusions());
        totals.put("degradedRate", totalCalls == 0 ? 0.0
                : Math.round(totalDegraded * 10000.0 / totalCalls) / 10000.0);

        Map<String, Object> report = new java.util.LinkedHashMap<>();
        report.put("spec", "model-usage/v1");
        report.put("note", "按日与按线程聚合 token 与调用次数；降级次数与影响结论条数；"
                + "密钥零落盘（keyPresent + 指纹前 4 位）。成功与失败都计入。");
        report.put("totals", totals);
        report.put("byDay", byDay);
        report.put("byThread", byThread);
        return report;
    }

    @SuppressWarnings("unchecked")
    private static void aggregate(Map<String, Object> bucket, String key, CallEntry e) {
        Map<String, Object> row = (Map<String, Object>) bucket.computeIfAbsent(key,
                k -> {
                    Map<String, Object> r = new java.util.LinkedHashMap<>();
                    r.put("calls", 0L);
                    r.put("promptTokens", 0L);
                    r.put("completionTokens", 0L);
                    r.put("degradedCount", 0L);
                    return r;
                });
        row.put("calls", (Long) row.get("calls") + 1);
        row.put("promptTokens", (Long) row.get("promptTokens") + e.promptTokens());
        row.put("completionTokens", (Long) row.get("completionTokens") + e.completionTokens());
        if (e.degraded()) {
            row.put("degradedCount", (Long) row.get("degradedCount") + 1);
        }
    }

    /** 配额统计落盘 reports/model-usage.json（Task 33）。 */
    public synchronized void writeUsageReport(Path file) throws IOException {
        if (file.getParent() != null) {
            Files.createDirectories(file.getParent());
        }
        Files.writeString(file,
                MAPPER.writerWithDefaultPrettyPrinter().writeValueAsString(usageReport()),
                StandardCharsets.UTF_8);
    }

    /** 落盘为 JSON Lines（审计包导出用，Task 29/33 复用）。 */
    public synchronized void writeJsonl(Path file) throws IOException {
        StringBuilder sb = new StringBuilder();
        for (CallEntry e : entries) {
            sb.append(MAPPER.writeValueAsString(e)).append('\n');
        }
        if (file.getParent() != null) {
            Files.createDirectories(file.getParent());
        }
        Files.writeString(file, sb.toString(), StandardCharsets.UTF_8);
    }

    /** 全文扫描：审计内容里不得出现 key 明文（测试用）。 */
    public String dumpForLeakScan() {
        StringBuilder sb = new StringBuilder();
        for (CallEntry e : entries) {
            try {
                sb.append(MAPPER.writeValueAsString(e)).append('\n');
            } catch (IOException ignored) {
                // 审计条目都是简单记录，不会序列化失败
            }
        }
        return sb.toString();
    }

    private static String hostOf(String baseUrl) {
        if (baseUrl == null) {
            return "";
        }
        try {
            return URI.create(baseUrl).getHost();
        } catch (IllegalArgumentException e) {
            return baseUrl;
        }
    }
}