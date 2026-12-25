package io.hospital.eqparts.gold;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.hospital.eqparts.binding.BindingEngine;
import io.hospital.eqparts.binding.StockConflictChecker;
import io.hospital.eqparts.binding.SubmitGateEvaluator;
import io.hospital.eqparts.domain.Conclusion;
import io.hospital.eqparts.domain.DemandRequest;
import io.hospital.eqparts.domain.DispatchDraft;
import io.hospital.eqparts.domain.PartsSnapshot;
import io.hospital.eqparts.domain.ReasonCode;
import io.hospital.eqparts.domain.SourceRef;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * 三源占用冲突报告（Task 19）：四条边界用例跑真实判定内核，
 * 落 {@code reports/stock-conflict.md}：差异明细（字段级 + 取数时间 + 定位）、
 * 冲突件不进可递交清单的断言。
 *
 * <p>纯函数（无时间戳），同一命令重跑得到同一份报告。
 * 用法：
 * <pre>
 * mvn -q compile exec:java -Dexec.mainClass=io.hospital.eqparts.gold.StockConflictReport
 * </pre>
 */
public final class StockConflictReport {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private StockConflictReport() {
    }

    public static void main(String[] args) throws Exception {
        Path out = Path.of("reports/stock-conflict.md");
        String md = build();
        if (out.getParent() != null) {
            Files.createDirectories(out.getParent());
        }
        Files.writeString(out, md, StandardCharsets.UTF_8);
        System.out.println("[stock-conflict] 落盘 " + out);
    }

    public static String build() {
        List<Map<String, Object>> cases = List.of(
                caseRow("三源一致", reading(2, 1), reading(2, 1), reading(2, 1)),
                caseRow("接口与库视图冲突", reading(2, 1), reading(2, 0), reading(2, 1)),
                caseRow("三源全不同", reading(2, 1), reading(3, 1), reading(4, 2)),
                caseRow("脏占用（占用大于在库）", reading(2, 3), reading(2, 3), reading(2, 3)));

        StringBuilder md = new StringBuilder();
        md.append("# 三源占用交叉核对报告（stock-conflict）\n\n");
        md.append("> 复现命令：`mvn -q compile exec:java ")
                .append("-Dexec.mainClass=io.hospital.eqparts.gold.StockConflictReport`　")
                .append("（同一 (sku, warehouse) 的 onHand / reserved 逐字段比对）\n");
        md.append("> 消解纪律：接口优先于库视图（权威源优先），文件投递为补充；")
                .append("权威两源冲突 → 该件 UNRESOLVED 并列两套数字，**不进可递交条目清单**；")
                .append("脏占用（reserved 为负或大于 onHand）→ 判脏数据拒判，提示「库存占用异常，请库管核对」。\n\n");
        md.append("| 用例 | 接口(api) | 库视图(dbView) | 文件投递(file) | 判定 | 拒判码 | 差异明细 |\n");
        md.append("|---|---|---|---|---|---|---|\n");
        for (Map<String, Object> c : cases) {
            md.append("| ").append(c.get("name"))
                    .append(" | ").append(c.get("api"))
                    .append(" | ").append(c.get("dbView"))
                    .append(" | ").append(c.get("file"))
                    .append(" | ").append(c.get("verdictZh"))
                    .append(" | ").append(c.get("reason"))
                    .append(" | ").append(c.get("diffs"))
                    .append(" |\n");
        }
        md.append("\n## 逐例说明\n\n");
        for (Map<String, Object> c : cases) {
            md.append("### ").append(c.get("name")).append("\n\n");
            md.append("- 判定：**").append(c.get("verdictZh")).append("**（")
                    .append(c.get("reason")).append("）\n");
            md.append("- 结论明细：").append(c.get("detail")).append("\n");
            @SuppressWarnings("unchecked")
            List<String> diffs = (List<String>) c.get("diffList");
            if (diffs.isEmpty()) {
                md.append("- 差异明细：无（三源一致）\n");
            } else {
                md.append("- 差异明细（字段级 + 取数时间 + 定位）：\n");
                for (String d : diffs) {
                    md.append("  - ").append(d).append("\n");
                }
            }
            md.append("- 出处：").append(c.get("evidenceCount")).append(" 条（各路读数 + 库存行可点回）\n");
            md.append("- 可递交清单：").append(c.get("submittable")).append("\n\n");
        }
        md.append("## 可递交清单断言\n\n");
        md.append("四条用例中，凡判定非 ACCEPT 的（冲突 / 脏占用）均**不出现**在可递交条目清单里")
                .append("（SubmitGateEvaluator 闸门：非 ACCEPT 条目阻塞递交，出站计数 0）；")
                .append("三源一致用例正常进判定。\n");
        return md.toString();
    }

    private static StockConflictChecker.StockReading reading(int onHand, int reserved) {
        return new StockConflictChecker.StockReading(
                null, onHand, reserved, "2026-11-01 08:0", null);
    }

    private static Map<String, Object> caseRow(String name,
                                               StockConflictChecker.StockReading api,
                                               StockConflictChecker.StockReading dbView,
                                               StockConflictChecker.StockReading file) {
        api = withSource(api, "api", "parts 接口返回", "2026-11-01 08:01");
        dbView = withSource(dbView, "dbView", "PARTS_STOCK 视图列", "2026-11-01 08:02");
        file = withSource(file, "file", "导出第 3 行", "2026-11-01 08:00");

        StockConflictChecker.ConflictReport report =
                StockConflictChecker.compare("0088005", "W1", List.of(file, api, dbView));

        // 跑真实判定内核（库存行与接口一致：在库 2 占用 1 或脏占用的原始值）。
        DemandRequest request = new DemandRequest("WO-EXAMPLE-001", "EQ-EXAMPLE-001",
                "SN-EXAMPLE-001", "BS-200", "A", "2026-11-01",
                List.of(new DemandRequest.DemandItem("0088005", 1)));
        PartsSnapshot row = new PartsSnapshot("WO-EXAMPLE-001", "EQ-EXAMPLE-001", "BS-200", "A",
                "SN-EXAMPLE-001", "0088005", api.onHand(), api.reserved(), "",
                "城东库·A区·1号架", "2026-01-01", "2026-12-31", "示例医疗", "HT-EXAMPLE-001",
                SourceRef.fileCell("stock-conflict-report", "备件库存", 3, "备件料号", "0088005"));
        Map<String, List<StockConflictChecker.StockReading>> sources =
                Map.of("0088005", List.of(file, api, dbView));
        List<Conclusion> conclusions =
                new BindingEngine("stock-conflict-report", null, sources).evaluate(request, List.of(row));
        Conclusion c = conclusions.get(0);

        SubmitGateEvaluator.GateDecision gate =
                SubmitGateEvaluator.evaluate(conclusions, List.of());
        // 可递交清单看条目本身的判定（与是否已勾选无关）：非 ACCEPT 永远不进清单。
        String submittable = c.verdict().blocksSubmit()
                ? ("不在可递交清单（" + (c.reason() == ReasonCode.DIRTY_RESERVED
                        ? "脏占用拒判" : c.reason() == ReasonCode.STOCK_CONFLICT
                        ? "冲突件待人工核对" : "非 ACCEPT 条目") + "）")
                : "在可递交清单（逐条勾选后；本轮外发计数 " + gate.externalCalls() + "）";

        Map<String, Object> m = new java.util.LinkedHashMap<>();
        m.put("name", name);
        m.put("api", api.onHand() + "/" + api.reserved());
        m.put("dbView", dbView.onHand() + "/" + dbView.reserved());
        m.put("file", file.onHand() + "/" + file.reserved());
        m.put("verdictZh", c.verdict().zh());
        m.put("reason", c.reason().name());
        m.put("detail", c.detail());
        m.put("diffs", report.diffs().isEmpty() ? "无" : String.join("；", report.diffs()));
        m.put("diffList", report.diffs());
        m.put("evidenceCount", c.evidenceRefs().size());
        m.put("submittable", submittable);
        return m;
    }

    private static StockConflictChecker.StockReading withSource(
            StockConflictChecker.StockReading r, String source, String locator, String at) {
        return new StockConflictChecker.StockReading(source, r.onHand(), r.reserved(), at, locator);
    }
}