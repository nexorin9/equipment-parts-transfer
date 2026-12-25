package io.hospital.eqparts;

import io.hospital.eqparts.agent.AgentLoop;
import io.hospital.eqparts.agent.AgentTools;
import io.hospital.eqparts.agent.DegradationMatrix;
import io.hospital.eqparts.agent.ModeProfile;
import io.hospital.eqparts.agent.ToolCatalog;
import io.hospital.eqparts.agent.ToolContract;
import io.hospital.eqparts.agent.ToolResult;
import io.hospital.eqparts.agent.ToolSchema;
import io.hospital.eqparts.agent.TurnContext;
import io.hospital.eqparts.audit.InMemoryThreadRepository;
import io.hospital.eqparts.domain.AgentMode;
import io.hospital.eqparts.domain.Conclusion;
import io.hospital.eqparts.domain.DemandRequest;
import io.hospital.eqparts.domain.DispatchDraft;
import io.hospital.eqparts.domain.ReasonCode;
import io.hospital.eqparts.domain.ToolFamily;
import io.hospital.eqparts.domain.Verdict;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 工具契约注册表 + 入参校验 + 返回结构校验验收（Task 28，agent v5）：
 * 注册表自检通过；五类非法调用各被拒并返回可读原因；
 * ASK 模式下写回工具被拒并留痕；契约违例计入降级矩阵。
 */
class ToolContractTest {

    private static ToolCatalog healthy() {
        return AgentTools.standard(
                args -> ToolResult.ok(Map.of("assetNo", "EQ-1", "model", "BS-200",
                        "suffix", "A", "serialNo", "SN-1", "warrantyFrom", "2026-01-01",
                        "warrantyTo", "2026-12-31", "vendor", "示例医疗",
                        "contractNo", "HT-1")),
                args -> ToolResult.ok(Map.of("sku", args.get("sku"), "onHand", 2,
                        "reserved", 1, "inTransitEta", "", "location", "城东库")),
                args -> ToolResult.ok(Map.of()),
                args -> ToolResult.ok(List.of()),
                args -> ToolResult.ok(Map.of("receiptNo", "R-1")),
                args -> ToolResult.ok(Map.of()));
    }

    @Test
    @DisplayName("注册表自检：工具名唯一、schema 可编译、family 与写策略齐全")
    void registrySelfCheckPasses() {
        ToolCatalog catalog = healthy();
        assertAll(
                () -> assertTrue(catalog.selfCheck().isEmpty(),
                        "自检问题清单必须为空：" + catalog.selfCheck()),
                () -> assertEquals(6, catalog.size()),
                () -> assertEquals(6, catalog.all().stream()
                        .map(ToolContract::name).distinct().count(), "工具名唯一"));
        for (ToolContract t : catalog.all()) {
            assertAll(
                    () -> assertNotNull(t.family(), t.name() + " 缺 family"),
                    () -> assertNotNull(t.writePolicy(), t.name() + " 缺写策略"),
                    () -> assertNotNull(t.inputSchema(), t.name() + " 缺入参 schema"),
                    () -> assertNotNull(t.returnShape(), t.name() + " 缺返回结构"),
                    () -> assertTrue(t.inputSchema().check().isEmpty(),
                            t.name() + " schema 自检：" + t.inputSchema().check()));
        }
        // 写策略与家族联动：唯一外发工具是 ACT + EXTERNAL。
        ToolContract submit = catalog.byName(AgentTools.SUBMIT_DISPATCH);
        assertAll(
                () -> assertEquals(ToolFamily.ACT, submit.family()),
                () -> assertEquals(ModeProfile.WritePolicy.EXTERNAL, submit.writePolicy()));
    }

    @Test
    @DisplayName("非法调用 1/5 缺字段：read_parts 缺 sku → 拒绝并给可读原因")
    void missingFieldRejected() {
        ToolResult r = healthy().dispatch(AgentTools.READ_PARTS, Map.of(),
                ModeProfile.of(AgentMode.PLAN));
        assertAll(
                () -> assertTrue(r.rejected()),
                () -> assertTrue(r.rejectionReason().contains("缺必填字段 sku"),
                        r.rejectionReason()),
                () -> assertFalse(r.ok()));
    }

    @Test
    @DisplayName("非法调用 2/5 类型错：sku 传整数 → 拒绝并指出应为字符串")
    void wrongTypeRejected() {
        ToolResult r = healthy().dispatch(AgentTools.READ_PARTS, Map.of("sku", 12345),
                ModeProfile.of(AgentMode.PLAN));
        assertAll(
                () -> assertTrue(r.rejected()),
                () -> assertTrue(r.rejectionReason().contains("应为字符串"),
                        r.rejectionReason()));
    }

    @Test
    @DisplayName("非法调用 2b/5 格式错：件号含非法字符 → pattern 拒绝")
    void badPatternRejected() {
        ToolResult r = healthy().dispatch(AgentTools.READ_PARTS,
                Map.of("sku", "bad sku!"), ModeProfile.of(AgentMode.PLAN));
        assertAll(
                () -> assertTrue(r.rejected()),
                () -> assertTrue(r.rejectionReason().contains("格式不符"), r.rejectionReason()));
    }

    @Test
    @DisplayName("非法调用 3/5 未知工具 → 可读拒绝，不抛异常栈")
    void unknownToolRejected() {
        ToolResult r = healthy().dispatch("no_such_tool", Map.of(),
                ModeProfile.of(AgentMode.PLAN));
        assertAll(
                () -> assertTrue(r.rejected()),
                () -> assertTrue(r.rejectionReason().contains("未知工具"), r.rejectionReason()));
    }

    @Test
    @DisplayName("非法调用 4/5 越权工具：ASK 模式下 submit_dispatch_request 被拒并留痕")
    void unauthorizedToolRejectedInAskMode() {
        ModeProfile ask = ModeProfile.of(AgentMode.ASK);
        ToolResult r = healthy().dispatch(AgentTools.SUBMIT_DISPATCH,
                Map.of("threadId", "TH-1", "woNo", "WO-1", "draftJson", "{}",
                        "operator", "张工"),
                ask);
        assertAll(
                () -> assertTrue(r.rejected(), "ASK 模式不得派发 ACT 工具"),
                () -> assertFalse(r.rejectionReason().isBlank()),
                () -> assertTrue(r.rejectionReason().contains("ASK")
                        || r.rejectionReason().contains("只读")
                        || r.rejectionReason().contains("不得"), r.rejectionReason()));
        // EDIT 模式下同一调用通过入参校验（白名单内）。
        ToolResult ok = healthy().dispatch(AgentTools.SUBMIT_DISPATCH,
                Map.of("threadId", "TH-1", "woNo", "WO-1", "draftJson", "{}",
                        "operator", "张工"),
                ModeProfile.of(AgentMode.EDIT));
        assertTrue(ok.ok() || ok.failed(), "EDIT 模式白名单内（契约通过后才到处理实现）");
    }

    @Test
    @DisplayName("非法调用 5/5 返回畸形：缺契约字段 → 契约违例计入降级矩阵，不当结论")
    void malformedReturnIsContractViolation() {
        DegradationMatrix matrix = DegradationMatrix.defaults();
        // read_parts 返回缺 onHand/reserved 的畸形对象。
        ToolCatalog catalog = AgentTools.standard(
                args -> ToolResult.ok(Map.of("assetNo", "EQ-1", "model", "BS-200",
                        "suffix", "A", "serialNo", "SN-1", "warrantyFrom", "",
                        "warrantyTo", "", "vendor", "", "contractNo", "")),
                args -> ToolResult.ok(Map.of("sku", args.get("sku"), "location", "城东库")),
                args -> ToolResult.ok(Map.of()),
                args -> ToolResult.ok(List.of()),
                args -> ToolResult.ok(Map.of("receiptNo", "R")),
                args -> ToolResult.ok(Map.of()));

        // 直接派发：违例被标记。
        ToolResult r = catalog.dispatch(AgentTools.READ_PARTS, Map.of("sku", "0088005"),
                ModeProfile.of(AgentMode.PLAN));
        assertAll(
                () -> assertTrue(r.contractViolation()),
                () -> assertTrue(r.failureDetail().contains("契约违例"), r.failureDetail()),
                () -> assertTrue(r.failureDetail().contains("onHand"), r.failureDetail()));

        // 经 AgentLoop：违例计入降级矩阵 + 留痕 + 结论标「未取到」。
        InMemoryThreadRepository repo = new InMemoryThreadRepository();
        repo.createThread("TH-CV", "WO-1", "EQ-1", AgentMode.PLAN);
        DemandRequest request = new DemandRequest("WO-1", "EQ-1", "SN-1", "BS-200", "A",
                "2026-11-01", List.of(new DemandRequest.DemandItem("0088005", 1)));
        AgentLoop loop = new AgentLoop(catalog, repo, matrix);
        DispatchDraft draft = loop.runTurn("TH-CV", new TurnContext(request, "W1"));

        assertAll(
                () -> assertTrue(matrix.contractViolationCount() >= 1,
                        "契约违例计入降级矩阵，实际 " + matrix.contractViolationCount()),
                () -> assertTrue(repo.events("TH-CV").stream()
                        .anyMatch(e -> e.type().equals("TOOL_CONTRACT_VIOLATION")),
                        "违例留痕"),
                () -> assertEquals(Verdict.UNRESOLVED, draft.conclusions().get(0).verdict(),
                        "畸形返回不当结论"),
                () -> assertEquals(ReasonCode.NOT_FETCHED, draft.conclusions().get(0).reason(),
                        "走降级标「未取到」"),
                () -> assertTrue(draft.conclusions().get(0).detail().contains("未取到"),
                        draft.conclusions().get(0).detail()));
    }

    @Test
    @DisplayName("合法入参通过校验；枚举与长度规格可单测")
    void validArgsPassAndSpecsWork() {
        ToolResult ok = healthy().dispatch(AgentTools.READ_PARTS,
                Map.of("sku", "0088005", "warehouse", "W1"), ModeProfile.of(AgentMode.PLAN));
        assertTrue(ok.ok());

        // 枚举规格：取值不在枚举内 → 拒绝。
        ToolSchema.InputSchema enumSchema = new ToolSchema.InputSchema(
                List.of("level"),
                Map.of("level", new ToolSchema.PropertySpec("string", 1, null, null, null,
                        List.of("A", "B"), null, null)));
        assertEquals("level 取值 C 不在枚举 [A, B] 内",
                ToolSchema.validate(enumSchema, Map.of("level", "C")));
        assertNull2(ToolSchema.validate(enumSchema, Map.of("level", "A")));

        // 长度规格：超上限 → 拒绝。
        ToolSchema.InputSchema lenSchema = new ToolSchema.InputSchema(
                List.of("note"),
                Map.of("note", ToolSchema.PropertySpec.string(5)));
        assertTrue(ToolSchema.validate(lenSchema, Map.of("note", "abcdef")).contains("过长"));
    }

    private static void assertNull2(String s) {
        if (s != null) {
            throw new AssertionError("expected null but was: " + s);
        }
    }

    @Test
    @DisplayName("注册时 schema 自检：required 未声明 / pattern 不可编译 → 拒绝注册")
    void registrationRejectsBadSchema() {
        ToolCatalog catalog = new ToolCatalog();
        // required 引用了未声明的字段。
        assertThrows2(() -> catalog.register(new ToolContract("bad1", ToolFamily.READ,
                ModeProfile.WritePolicy.NONE, "d", args -> ToolResult.ok(Map.of()),
                new ToolSchema.InputSchema(List.of("ghost"), Map.of()),
                ToolSchema.ReturnShape.object())), "required ⊆ properties");
        // pattern 不可编译。
        assertThrows2(() -> catalog.register(new ToolContract("bad2", ToolFamily.READ,
                ModeProfile.WritePolicy.NONE, "d", args -> ToolResult.ok(Map.of()),
                new ToolSchema.InputSchema(List.of("x"),
                        Map.of("x", new ToolSchema.PropertySpec("string", 1, 8, null, null,
                                null, "^[unclosed", null))),
                ToolSchema.ReturnShape.object())), "pattern 可编译");
    }

    private static void assertThrows2(Runnable r, String what) {
        try {
            r.run();
            throw new AssertionError("应当拒绝注册：" + what);
        } catch (IllegalArgumentException expected) {
            // 注册自检拒绝，符合预期。
        }
    }
}