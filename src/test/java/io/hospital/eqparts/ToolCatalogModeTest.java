package io.hospital.eqparts;

import io.hospital.eqparts.agent.AgentTools;
import io.hospital.eqparts.agent.ModeProfile;
import io.hospital.eqparts.agent.ToolCatalog;
import io.hospital.eqparts.agent.ToolContract;
import io.hospital.eqparts.agent.ToolResult;
import io.hospital.eqparts.domain.AgentMode;
import io.hospital.eqparts.domain.ToolFamily;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 三档模式授权验收（Task 8，spec.md §11）：
 * ASK = {READ} ⊂ PLAN = {READ, MUTATE} ⊂ EDIT = {READ, MUTATE, ACT}；
 * 越权派发返回可读拒绝原因（不是异常栈）；注册表自检名字唯一、family 与写策略齐全。
 */
class ToolCatalogModeTest {

    private static ToolCatalog catalogWith(AtomicInteger submitCalls) {
        // Task 28 后契约带返回结构校验：fixture 返回契约合规形状（必备键齐）。
        return AgentTools.standard(
                args -> ToolResult.ok(Map.of("assetNo", args.get("assetNo"), "model", "BS-200",
                        "serialNo", "SN-1")),
                args -> ToolResult.ok(Map.of("sku", args.get("sku"), "onHand", 2, "reserved", 1)),
                args -> ToolResult.ok(Map.of("clauses", "整机保修 12 个月")),
                args -> ToolResult.ok(List.of()),
                args -> {
                    submitCalls.incrementAndGet();
                    return ToolResult.ok(Map.of("receiptNo", "RCPT-001"));
                },
                args -> ToolResult.ok(Map.of("saved", true)));
    }

    @Test
    @DisplayName("注册表：5 个院内工具 + 1 个本地草稿工具，family 与写策略可断言")
    void registryDeclaresFamiliesAndWritePolicies() {
        ToolCatalog catalog = catalogWith(new AtomicInteger());
        List<String> problems = catalog.selfCheck();
        assertAll(
                () -> assertTrue(problems.isEmpty(), "自检问题：" + problems),
                () -> assertEquals(6, catalog.size()),
                () -> assertEquals(ToolFamily.READ, catalog.byName(AgentTools.READ_ASSET).family()),
                () -> assertEquals(ToolFamily.READ, catalog.byName(AgentTools.READ_PARTS).family()),
                () -> assertEquals(ToolFamily.READ, catalog.byName(AgentTools.READ_WARRANTY).family()),
                () -> assertEquals(ToolFamily.READ, catalog.byName(AgentTools.READ_HISTORY).family()),
                () -> assertEquals(ToolFamily.MUTATE, catalog.byName(AgentTools.SAVE_DRAFT).family()),
                () -> assertEquals(ModeProfile.WritePolicy.LOCAL_ONLY,
                        catalog.byName(AgentTools.SAVE_DRAFT).writePolicy()),
                () -> assertEquals(ToolFamily.ACT, catalog.byName(AgentTools.SUBMIT_DISPATCH).family()),
                () -> assertEquals(ModeProfile.WritePolicy.EXTERNAL,
                        catalog.byName(AgentTools.SUBMIT_DISPATCH).writePolicy()));
    }

    @Test
    @DisplayName("ASK 模式调用写回工具：被拒且给出可读原因，处理实现根本不被执行")
    void askModeCannotDispatchWriteback() {
        AtomicInteger submitCalls = new AtomicInteger();
        ToolCatalog catalog = catalogWith(submitCalls);
        ModeProfile ask = ModeProfile.of(AgentMode.ASK);

        ToolResult result = catalog.dispatch(AgentTools.SUBMIT_DISPATCH, Map.of(), ask);
        assertAll(
                () -> assertFalse(result.ok()),
                () -> assertTrue(result.rejected()),
                () -> assertTrue(result.rejectionReason().contains("查"), result.rejectionReason()),
                () -> assertTrue(result.rejectionReason().contains("递交"), result.rejectionReason()),
                () -> assertEquals(0, submitCalls.get(), "越权派发不得触达处理实现"));
    }

    @Test
    @DisplayName("PLAN 模式：读与本地草稿放行，写回仍被拒")
    void planModeAllowsReadAndMutateButNotAct() {
        AtomicInteger submitCalls = new AtomicInteger();
        ToolCatalog catalog = catalogWith(submitCalls);
        ModeProfile plan = ModeProfile.of(AgentMode.PLAN);

        assertAll(
                () -> assertTrue(catalog.dispatch(AgentTools.READ_ASSET, Map.of("assetNo", "EQ-1"), plan).ok()),
                // Task 28：入参契约生效 —— 空参被拒，合规参放行。
                () -> assertTrue(catalog.dispatch(AgentTools.SAVE_DRAFT,
                        Map.of("threadId", "TH-1", "draftJson", "{}"), plan).ok()),
                () -> assertTrue(catalog.dispatch(AgentTools.SAVE_DRAFT, Map.of(), plan).rejected(),
                        "空参草稿派发应被入参契约拒绝"),
                () -> assertTrue(catalog.dispatch(AgentTools.SUBMIT_DISPATCH, Map.of(), plan).rejected()),
                () -> assertEquals(0, submitCalls.get()));
    }

    @Test
    @DisplayName("EDIT 模式：写回工具放行（仍需确认闸门，闸门在 AgentLoop.resume 里）")
    void editModeCanDispatchWriteback() {
        AtomicInteger submitCalls = new AtomicInteger();
        ToolCatalog catalog = catalogWith(submitCalls);
        ModeProfile edit = ModeProfile.of(AgentMode.EDIT);

        // Task 28：入参契约生效 —— 合规参才放行到处理实现。
        ToolResult result = catalog.dispatch(AgentTools.SUBMIT_DISPATCH,
                Map.of("threadId", "TH-1", "woNo", "WO-1", "draftJson", "{}", "operator", "张工"),
                edit);
        assertAll(
                () -> assertTrue(result.ok(), result.rejectionReason()),
                () -> assertEquals(1, submitCalls.get()));
    }

    @Test
    @DisplayName("未知工具：可读拒绝，不抛异常栈")
    void unknownToolIsRejectedReadably() {
        ToolCatalog catalog = catalogWith(new AtomicInteger());
        ToolResult result = catalog.dispatch("不存在的工具", Map.of(), ModeProfile.of(AgentMode.EDIT));
        assertAll(
                () -> assertFalse(result.ok()),
                () -> assertTrue(result.rejectionReason().contains("未知工具")));
    }

    @Test
    @DisplayName("工具实现抛错：记为一次可恢复失败（ToolResult.failed），不中断派发器")
    void toolExceptionBecomesRecoverableFailure() {
        ToolCatalog catalog = new ToolCatalog();
        catalog.register(new ToolContract("boom", ToolFamily.READ, ModeProfile.WritePolicy.NONE,
                "测试用会抛错的工具", args -> {
                    throw new IllegalStateException("连接超时");
                }));
        ToolResult result = catalog.dispatch("boom", Map.of(), ModeProfile.of(AgentMode.ASK));
        assertAll(
                () -> assertFalse(result.ok()),
                () -> assertTrue(result.failed()),
                () -> assertTrue(result.failureDetail().contains("连接超时"), result.failureDetail()));
    }

    @Test
    @DisplayName("注册表自检：重名注册直接抛错")
    void duplicateRegistrationThrows() {
        ToolCatalog catalog = catalogWith(new AtomicInteger());
        assertThrows(IllegalStateException.class, () -> catalog.register(
                new ToolContract(AgentTools.READ_ASSET, ToolFamily.READ,
                        ModeProfile.WritePolicy.NONE, "重复注册", args -> ToolResult.ok(null))));
    }
}