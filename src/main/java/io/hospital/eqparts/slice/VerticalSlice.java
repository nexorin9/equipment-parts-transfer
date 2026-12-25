package io.hospital.eqparts.slice;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import io.hospital.eqparts.adapters.FileDeliveryAdapter;
import io.hospital.eqparts.binding.BindingEngine;
import io.hospital.eqparts.domain.Conclusion;
import io.hospital.eqparts.domain.DemandRequest;
import io.hospital.eqparts.domain.DispatchDraft;
import io.hospital.eqparts.domain.PartsSnapshot;
import io.hospital.eqparts.domain.Verdict;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.List;

/**
 * 端到端竖切：真实形态导出 → 第一条带依据的绑定判定 → 落《备件调拨单》草稿。
 *
 * <p>一条命令可复现：
 * <pre>
 * mvn -q test
 * # 或直接跑：
 * java -cp target/classes:&lt;deps&gt; io.hospital.eqparts.slice.VerticalSlice \
 *      tests/samples/wo-request-001.json tests/samples/parts-export-001.xlsx out/dispatch-draft.json
 * </pre>
 *
 * <p>本轮只覆盖最窄一条路径：读文件投递形态 → 归一为 PartsSnapshot →
 * 绑定判定 → 草稿落盘。未经人工逐条勾选，不产生任何外发调用。
 */
public final class VerticalSlice {

    private static final DateTimeFormatter STAMP = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");

    private final ObjectMapper mapper = new ObjectMapper()
            .enable(SerializationFeature.INDENT_OUTPUT);

    public DispatchDraft run(Path requestFile, Path exportFile, Path outFile) throws Exception {
        DemandRequest request = mapper.readValue(requestFile.toFile(), DemandRequest.class);
        List<PartsSnapshot> snapshots = new FileDeliveryAdapter().read(exportFile);
        List<Conclusion> conclusions =
                new BindingEngine(requestFile.toString()).evaluate(request, snapshots);

        int accept = (int) conclusions.stream().filter(c -> c.verdict() == Verdict.ACCEPT).count();
        int reject = (int) conclusions.stream().filter(c -> c.verdict() == Verdict.REJECT).count();
        int unresolved = (int) conclusions.stream().filter(c -> c.verdict() == Verdict.UNRESOLVED).count();

        boolean gateOpen = !conclusions.isEmpty() && accept == conclusions.size();
        String gateReason = gateOpen
                ? "全部条目已判定通过，仍需工程师逐条勾选后才能递交"
                : "尚有 " + (reject + unresolved) + " 条未通过判定，未产生外发调用";

        DispatchDraft draft = new DispatchDraft(
                "DRAFT-" + request.woNo() + "-001",
                LocalDateTime.now().format(STAMP),
                "PLAN",
                request.woNo(),
                request.assetNo(),
                request.model(),
                request.suffix(),
                request.faultDate(),
                exportFile.toString(),
                "备件库存",
                snapshots.size(),
                conclusions,
                new DispatchDraft.Summary(conclusions.size(), accept, reject, unresolved),
                new DispatchDraft.SubmitGate(gateOpen, gateReason, 0));

        if (outFile != null) {
            Path parent = outFile.getParent();
            if (parent != null) {
                Files.createDirectories(parent);
            }
            Files.writeString(outFile, mapper.writeValueAsString(draft), StandardCharsets.UTF_8);
        }
        return draft;
    }

    public static void main(String[] args) throws Exception {
        if (args.length < 3) {
            System.err.println("用法: VerticalSlice <工单需求.json> <备件导出.xlsx> <草稿输出.json>");
            System.exit(2);
            return;
        }
        DispatchDraft draft = new VerticalSlice()
                .run(Path.of(args[0]), Path.of(args[1]), Path.of(args[2]));
        print(draft, Path.of(args[2]));
    }

    /** 终端输出：工程师当场看到的那几行。 */
    public static void print(DispatchDraft draft, Path outFile) {
        System.out.println("医学装备科备件调拨 · 竖切判定");
        System.out.println("工单 " + draft.woNo() + " / 资产 " + draft.assetNo()
                + " / " + draft.model() + " " + draft.suffix());
        System.out.println("来源 " + draft.sourceFile() + " · " + draft.sourceSheet()
                + " · " + draft.sourceRows() + " 行");
        System.out.println("─".repeat(72));
        for (Conclusion c : draft.conclusions()) {
            System.out.println("[" + c.verdict().zh() + "] " + c.sku() + " ×" + c.demandQty()
                    + "  " + c.reason().zh());
            System.out.println("         " + c.detail());
            if (!c.missingFields().isEmpty()) {
                System.out.println("         缺字段：" + String.join("、", c.missingFields()));
            }
            if (!c.dirtyFields().isEmpty()) {
                System.out.println("         脏字段：" + String.join("、", c.dirtyFields()));
            }
            for (var ref : c.evidenceRefs()) {
                System.out.println("         出处：" + ref.display());
            }
            System.out.println("         处置：" + c.reason().hint());
        }
        System.out.println("─".repeat(72));
        DispatchDraft.Summary s = draft.summary();
        System.out.println("合计 " + s.total() + " 条：通过 " + s.accept() + " · 不可用 " + s.reject()
                + " · 待人工 " + s.unresolved());
        System.out.println("写回闸门：" + (draft.submitGate().open() ? "已开" : "未开")
                + "（" + draft.submitGate().reason() + "）· 本轮外发调用 "
                + draft.submitGate().externalCalls() + " 次");
        if (outFile != null) {
            System.out.println("草稿已落盘：" + outFile);
        }
    }
}
