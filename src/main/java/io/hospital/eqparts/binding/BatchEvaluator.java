package io.hospital.eqparts.binding;

import io.hospital.eqparts.domain.Conclusion;
import io.hospital.eqparts.domain.DemandRequest;
import io.hospital.eqparts.domain.PartsSnapshot;
import io.hospital.eqparts.domain.ReasonCode;
import io.hospital.eqparts.domain.Verdict;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 多机台批量评估（Task 21，binding v7）。
 *
 * <p>工程师常一次带回同科室多台机器报警，需要一次评估多个资产并拿到一份可带走的汇总。
 * 纪律：
 * <ul>
 *   <li>逐件独立评估，中间结论不跨件共享；</li>
 *   <li>**单件失败隔离**：某件缺字段或某件取数失败 → 该件进「待人工确认」，
 *       其余件照常出结论；</li>
 *   <li>汇总口径：「共 N 件：可现取 K / 需等在途 M / 需替代件 P / 待人工确认 Q」，
 *       K+M+P+Q == N（各分类计数相加等于总数）；</li>
 *   <li>批量导出与单件导出**同结构**（单件是批量大小为 1 的特例），不搞两套格式；</li>
 *   <li>每条结论的证据定位逐件可点回（evidenceRefs 不丢）。</li>
 * </ul>
 *
 * <p>分类优先级（一组机器取最严重的一类）：取数失败 / 拒判 / 非库存类判不出 →
 * 待人工确认 Q；否则需替代件 P；否则需等在途 M；全部现取 → 可现取 K。
 */
public final class BatchEvaluator {

    /** 一台机器的批量需求：资产 + 工单 + 备件条目。 */
    public record BatchItem(
            String itemId,
            String woNo,
            String assetNo,
            String serialNo,
            String model,
            String suffix,
            String faultDate,
            String warehouse,
            List<DemandRequest.DemandItem> items) {

        public BatchItem {
            if (items == null || items.isEmpty()) {
                throw new IllegalArgumentException("批量条目 " + itemId + " 的 items 为空");
            }
        }

        public DemandRequest toRequest() {
            return new DemandRequest(woNo, assetNo, serialNo, model, suffix, faultDate, items);
        }
    }

    /** 取数失败（单件隔离的单位）：该件进「待人工确认」，不拖累整批。 */
    public static class BatchLoadException extends RuntimeException {
        public BatchLoadException(String itemId, String message) {
            super("批量取数失败（" + itemId + "）：" + message);
        }
    }

    /** 取数接口：生产按形态（file/http/db）实现；测试注入替身。失败抛 BatchLoadException。 */
    public interface BatchDataLoader {
        List<PartsSnapshot> load(BatchItem item);
    }

    /** 一组（一台机器）的评估结果。 */
    public record ItemSummary(
            String itemId,
            String assetNo,
            String woNo,
            String category,
            String categoryZh,
            int total,
            int accept,
            int reject,
            int unresolved,
            String failureReason,
            /** Task 26 分级：批量单件失败 = PARTIAL（保留成功条目，失败单列各带原因）。 */
            io.hospital.eqparts.agent.FailureClass failureClass,
            List<Conclusion> conclusions,
            Map<String, TransitDecider.Result> decisions) {
    }

    /** 整批汇总。 */
    public record BatchReport(
            int totalItems,
            int takeNow,
            int waitInTransit,
            int needSubstitute,
            int manualPending,
            String summaryLine,
            List<ItemSummary> items) {
    }

    private BatchEvaluator() {
    }

    public static BatchReport evaluate(List<BatchItem> batch, BatchDataLoader loader) {
        List<ItemSummary> summaries = new ArrayList<>();
        int takeNow = 0, wait = 0, substitute = 0, manual = 0;

        for (BatchItem item : batch) {
            List<Conclusion> conclusions = new ArrayList<>();
            Map<String, TransitDecider.Result> decisions = new LinkedHashMap<>();
            String failure = null;
            try {
                List<PartsSnapshot> snapshots = loader.load(item);
                BindingEngine.EvaluationResult result =
                        new BindingEngine("batch:" + item.itemId()).evaluateWithDecisions(
                                item.toRequest(), snapshots);
                conclusions = result.conclusions();
                decisions = result.decisions();
            } catch (BatchLoadException e) {
                failure = e.getMessage();
            } catch (RuntimeException e) {
                // 适配器统一错误形状（HttpProblem）也按单件失败隔离。
                failure = "取数失败（" + item.itemId() + "）：" + e.getMessage();
            }

            String[] category = categorize(failure, conclusions);
            summaries.add(new ItemSummary(
                    item.itemId(), item.assetNo(), item.woNo(),
                    category[0], category[1],
                    conclusions.size(),
                    (int) conclusions.stream().filter(c -> c.verdict() == Verdict.ACCEPT).count(),
                    (int) conclusions.stream().filter(c -> c.verdict() == Verdict.REJECT).count(),
                    (int) conclusions.stream().filter(c -> c.verdict() == Verdict.UNRESOLVED).count(),
                    failure,
                    failure == null ? null : io.hospital.eqparts.agent.FailureClass.PARTIAL,
                    conclusions, decisions));

            switch (category[0]) {
                case "TAKE_NOW" -> takeNow++;
                case "WAIT_IN_TRANSIT" -> wait++;
                case "NEED_SUBSTITUTE" -> substitute++;
                default -> manual++;
            }
        }

        int total = batch.size();
        String summaryLine = String.format("共 %d 件：可现取 %d / 需等在途 %d / 需替代件 %d / 待人工确认 %d",
                total, takeNow, wait, substitute, manual);
        return new BatchReport(total, takeNow, wait, substitute, manual, summaryLine,
                List.copyOf(summaries));
    }

    /** 分类：取最严重的一类。返回 [枚举名, 中文]。 */
    private static String[] categorize(String failure, List<Conclusion> conclusions) {
        if (failure != null) {
            return new String[]{"MANUAL_PENDING", "待人工确认（取数失败）"};
        }
        boolean hasSubstitute = false;
        boolean hasWait = false;
        for (Conclusion c : conclusions) {
            if (c.verdict() != Verdict.ACCEPT) {
                switch (c.reason()) {
                    case NEED_SUBSTITUTE, UNVERIFIED_COMPAT -> hasSubstitute = true;
                    case WAIT_IN_TRANSIT -> hasWait = true;
                    default -> {
                        // 拒判 / ETA 非法 / 三源冲突 / 字段缺失 …… 都要人工看。
                        return new String[]{"MANUAL_PENDING", "待人工确认"};
                    }
                }
            }
        }
        if (hasSubstitute) {
            return new String[]{"NEED_SUBSTITUTE", "需替代件"};
        }
        if (hasWait) {
            return new String[]{"WAIT_IN_TRANSIT", "需等在途"};
        }
        return new String[]{"TAKE_NOW", "可现取"};
    }

    /**
     * 批量导出 JSON（与单件导出同结构：单件 = items 长度为 1 的特例）。
     * 纯函数：同输入同输出，可重跑对拍。
     */
    public static String exportJson(BatchReport report) {
        StringBuilder sb = new StringBuilder();
        sb.append("{\n");
        sb.append("  \"spec\": \"batch-evaluation/v1\",\n");
        sb.append("  \"summary\": ").append(quote(report.summaryLine())).append(",\n");
        sb.append("  \"totalItems\": ").append(report.totalItems()).append(",\n");
        sb.append("  \"takeNow\": ").append(report.takeNow()).append(",\n");
        sb.append("  \"waitInTransit\": ").append(report.waitInTransit()).append(",\n");
        sb.append("  \"needSubstitute\": ").append(report.needSubstitute()).append(",\n");
        sb.append("  \"manualPending\": ").append(report.manualPending()).append(",\n");
        sb.append("  \"items\": [\n");
        for (int i = 0; i < report.items().size(); i++) {
            ItemSummary s = report.items().get(i);
            sb.append("    {\n");
            sb.append("      \"itemId\": ").append(quote(s.itemId())).append(",\n");
            sb.append("      \"assetNo\": ").append(quote(s.assetNo())).append(",\n");
            sb.append("      \"woNo\": ").append(quote(s.woNo())).append(",\n");
            sb.append("      \"category\": ").append(quote(s.category())).append(",\n");
            sb.append("      \"categoryZh\": ").append(quote(s.categoryZh())).append(",\n");
            sb.append("      \"total\": ").append(s.total()).append(",\n");
            sb.append("      \"accept\": ").append(s.accept()).append(",\n");
            sb.append("      \"reject\": ").append(s.reject()).append(",\n");
            sb.append("      \"unresolved\": ").append(s.unresolved()).append(",\n");
            sb.append("      \"failureReason\": ").append(s.failureReason() == null
                    ? "null" : quote(s.failureReason())).append(",\n");
            sb.append("      \"failureClass\": ").append(s.failureClass() == null
                    ? "null" : quote(s.failureClass().name())).append(",\n");
            sb.append("      \"conclusions\": [\n");
            for (int j = 0; j < s.conclusions().size(); j++) {
                Conclusion c = s.conclusions().get(j);
                sb.append("        {\"sku\": ").append(quote(c.sku()))
                        .append(", \"verdict\": ").append(quote(c.verdict().name()))
                        .append(", \"reason\": ").append(quote(c.reason().name()))
                        .append(", \"detail\": ").append(quote(c.detail()))
                        .append(", \"evidenceRefs\": ").append(c.evidenceRefs().size())
                        .append("}").append(j < s.conclusions().size() - 1 ? "," : "").append("\n");
            }
            sb.append("      ]\n");
            sb.append("    }").append(i < report.items().size() - 1 ? "," : "").append("\n");
        }
        sb.append("  ]\n");
        sb.append("}\n");
        return sb.toString();
    }

    private static String quote(String s) {
        return "\"" + s.replace("\\", "\\\\").replace("\"", "\\\"")
                .replace("\n", "\\n").replace("\r", "\\r").replace("\t", "\\t") + "\"";
    }
}