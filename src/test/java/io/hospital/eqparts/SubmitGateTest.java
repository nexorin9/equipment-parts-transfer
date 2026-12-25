package io.hospital.eqparts;

import io.hospital.eqparts.binding.SubmitGateEvaluator;
import io.hospital.eqparts.binding.SubmitGateEvaluator.GateDecision;
import io.hospital.eqparts.binding.SubmitGateEvaluator.ItemConfirmation;
import io.hospital.eqparts.domain.Conclusion;
import io.hospital.eqparts.domain.ConfirmState;
import io.hospital.eqparts.domain.ReasonCode;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * R6 写回闸门验收（Task 6）：闸门未过 → 外发调用计数恒为 0；
 * 保外条目未做成本二次确认 → 不放行；逐条确认留痕（谁 / 何时）。
 */
class SubmitGateTest {

    private static Conclusion accepted(String sku, String warrantyState) {
        return Conclusion.accepted(sku, 1, "可用 1 件；" + warrantyState, List.of(), 1,
                warrantyState, "经验推断 · 待医学装备科核定（spec.md §13）", null, "城东库·A区·1号架");
    }

    private static Conclusion blocked(String sku, ReasonCode reason) {
        return Conclusion.rejected(sku, 1, reason, "拒判样例", List.of(), List.of(), List.of());
    }

    private static ItemConfirmation conf(String sku, ConfirmState state, boolean cost) {
        return new ItemConfirmation(sku, state, cost, "张工（医学装备科）", "2026-12-20 10:00");
    }

    @Test
    @DisplayName("全部未确认：闸门关闭，阻塞明细点名，外发计数 0")
    void gateClosedWithoutConfirmations() {
        GateDecision d = SubmitGateEvaluator.evaluate(
                List.of(accepted("0088005", "保内")), List.of());
        assertAll(
                () -> assertFalse(d.open()),
                () -> assertEquals(0, d.externalCalls(), "闸门评估本身不得产生外发调用"),
                () -> assertTrue(d.reason().contains("未逐条确认"), d.reason()),
                () -> assertEquals(1, d.blockingItems().size()),
                () -> assertEquals("0088005", d.blockingItems().get(0).get("sku")));
    }

    @Test
    @DisplayName("全部 CONFIRMED（保内）：闸门放行")
    void gateOpensWhenAllConfirmed() {
        GateDecision d = SubmitGateEvaluator.evaluate(
                List.of(accepted("0088005", "保内"), accepted("0088006", "保内")),
                List.of(conf("0088005", ConfirmState.CONFIRMED, false),
                        conf("0088006", ConfirmState.CONFIRMED, false)));
        assertAll(
                () -> assertTrue(d.open(), d.reason()),
                () -> assertEquals(0, d.externalCalls()),
                () -> assertTrue(d.blockingItems().isEmpty()));
    }

    @Test
    @DisplayName("保外条目已勾但未做成本二次确认：闸门仍关闭")
    void gateClosedForOutOfWarrantyWithoutCostConfirm() {
        GateDecision d = SubmitGateEvaluator.evaluate(
                List.of(accepted("0088005", "保外")),
                List.of(conf("0088005", ConfirmState.CONFIRMED, false)));
        assertAll(
                () -> assertFalse(d.open()),
                () -> assertTrue(d.reason().contains("成本二次确认"), d.reason()),
                () -> assertEquals(0, d.externalCalls()));
    }

    @Test
    @DisplayName("保外条目完成成本二次确认：闸门放行且说明含保外确认")
    void gateOpensWithCostConfirm() {
        GateDecision d = SubmitGateEvaluator.evaluate(
                List.of(accepted("0088005", "保外")),
                List.of(conf("0088005", ConfirmState.CONFIRMED, true)));
        assertAll(
                () -> assertTrue(d.open(), d.reason()),
                () -> assertTrue(d.reason().contains("保外成本二次确认"), d.reason()));
    }

    @Test
    @DisplayName("判定未通过（REJECT / UNRESOLVED）的条目永远阻塞闸门")
    void gateClosedWhenVerdictNotAccepted() {
        GateDecision rej = SubmitGateEvaluator.evaluate(
                List.of(blocked("0088005", ReasonCode.ASSET_MISMATCH)),
                List.of(conf("0088005", ConfirmState.CONFIRMED, false)));
        GateDecision unresolved = SubmitGateEvaluator.evaluate(
                List.of(Conclusion.unresolved("0088006", 1, ReasonCode.AMBIGUOUS_SKU,
                        "候选多于一个", List.of(), List.of(), List.of())),
                List.of(conf("0088006", ConfirmState.CONFIRMED, false)));
        assertAll(
                () -> assertFalse(rej.open()),
                () -> assertTrue(rej.reason().contains("未通过判定"), rej.reason()),
                () -> assertFalse(unresolved.open()),
                () -> assertEquals(0, rej.externalCalls()),
                () -> assertEquals(0, unresolved.externalCalls()));
    }

    @Test
    @DisplayName("部分确认：只阻塞未勾的条目，已勾的不重复催")
    void gateBlocksOnlyPendingItems() {
        GateDecision d = SubmitGateEvaluator.evaluate(
                List.of(accepted("0088005", "保内"), accepted("0088006", "保内")),
                List.of(conf("0088005", ConfirmState.CONFIRMED, false)));
        assertAll(
                () -> assertFalse(d.open()),
                () -> assertEquals(1, d.blockingItems().size()),
                () -> assertEquals("0088006", d.blockingItems().get(0).get("sku")));
    }
}