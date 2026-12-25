package io.hospital.eqparts;

import io.hospital.eqparts.binding.BindingEngine;
import io.hospital.eqparts.domain.Conclusion;
import io.hospital.eqparts.domain.DemandRequest;
import io.hospital.eqparts.domain.PartsSnapshot;
import io.hospital.eqparts.domain.ReasonCode;
import io.hospital.eqparts.domain.SourceRef;
import io.hospital.eqparts.domain.Verdict;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.nio.charset.Charset;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 边界异常集验收（Task 6）：脏 SKU / 空库存 / 负库存 / 超长字段 / 多后缀并存 /
 * GB18030 货位 / 序列号缺失 —— 全部显式拒判或点名判不出，
 * 禁止任何静默默认值兜底（spec.md §6 / CLAUDE.md Phase 4 硬约束）。
 */
class BoundaryCaseTest {

    private static final String REQ_FILE = "boundary-test-request";

    private static DemandRequest request(String sku, int qty) {
        return new DemandRequest("WO-EXAMPLE-001", "EQ-EXAMPLE-001", "SN-EXAMPLE-001",
                "BS-200", "A", "2026-11-01",
                List.of(new DemandRequest.DemandItem(sku, qty)));
    }

    /** 一条全字段合法的库存行。 */
    private static PartsSnapshot valid(String sku) {
        return row(sku, 2, 1, "城东库·A区·1号架", "SN-EXAMPLE-001", "A", "BS-200",
                "WO-EXAMPLE-001", "EQ-EXAMPLE-001", "2026-01-01", "2026-12-31",
                "示例医疗", "HT-EXAMPLE-001", "");
    }

    private static PartsSnapshot row(String sku, Integer onHand, Integer reserved, String location,
                                     String serialNo, String suffix, String model,
                                     String woNo, String assetNo,
                                     String warrantyFrom, String warrantyTo,
                                     String vendor, String contractNo, String inTransitEta) {
        SourceRef ref = SourceRef.fileCell(REQ_FILE, "边界样例", 7, "备件料号", sku);
        return new PartsSnapshot(woNo, assetNo, model, suffix, serialNo, sku, onHand, reserved,
                inTransitEta, location, warrantyFrom, warrantyTo, vendor, contractNo, ref);
    }

    private static Conclusion judge(DemandRequest request, List<PartsSnapshot> rows) {
        List<Conclusion> conclusions = new BindingEngine(REQ_FILE).evaluate(request, rows);
        assertEquals(1, conclusions.size());
        return conclusions.get(0);
    }

    @Test
    @DisplayName("脏 SKU 之写法差异：空格 / 全角归一后正确判定（不归一成脏数据）")
    void whitespaceAndFullWidthAreNormalizedNotDirty() {
        Conclusion c = judge(request(" 0088005 ", 1), List.of(valid("0088005")));
        assertEquals(Verdict.ACCEPT, c.verdict(), c.detail());

        DemandRequest fullWidth = new DemandRequest("WO-EXAMPLE-001", "ＥＱ-ＥＸＡＭＰＬＥ-００１",
                "SN-EXAMPLE-001", "BS-200", "A", "2026-11-01",
                List.of(new DemandRequest.DemandItem("００８８００５", 1)));
        Conclusion c2 = judge(fullWidth, List.of(valid("0088005")));
        assertEquals(Verdict.ACCEPT, c2.verdict(), c2.detail());
    }

    @Test
    @DisplayName("脏 SKU 之前导零丢失：拒判报出原值，不静默补零")
    void leadingZeroLostIsRejected() {
        Conclusion c = judge(request("0088001", 1), List.of(valid("88001")));
        assertAll(
                () -> assertEquals(Verdict.REJECT, c.verdict()),
                () -> assertEquals(ReasonCode.SKU_LEADING_ZERO_LOST, c.reason()),
                () -> assertTrue(c.dirtyFields().contains("sku")),
                () -> assertTrue(c.detail().contains("88001"), "要点出导出原值：" + c.detail()));
    }

    @Test
    @DisplayName("空库存：件号找不到 → 拒判，不编造候选")
    void emptyInventoryIsRejected() {
        Conclusion c = judge(request("0088005", 1), List.of());
        assertAll(
                () -> assertEquals(Verdict.REJECT, c.verdict()),
                () -> assertEquals(ReasonCode.SKU_NOT_FOUND, c.reason()));
    }

    @Test
    @DisplayName("负库存 / 占用缺失 / 占用大于在库：一律拒判点名")
    void dirtyQuantitiesAreRejected() {
        Conclusion neg = judge(request("0088005", 1), List.of(valid2(-1, 0)));
        Conclusion noReserved = judge(request("0088005", 1), List.of(valid2(2, null)));
        Conclusion overReserved = judge(request("0088005", 1), List.of(valid2(2, 3)));
        assertAll(
                () -> assertEquals(ReasonCode.DIRTY_ON_HAND, neg.reason()),
                () -> assertEquals(Verdict.REJECT, neg.verdict()),
                () -> assertEquals(ReasonCode.RESERVED_MISSING, noReserved.reason()),
                () -> assertTrue(noReserved.detail().contains("占用"), noReserved.detail()),
                // 占用 > 在库：可用为负，v1 按 NO_AVAILABLE_QTY 拒判；
                // Task 19 三源交叉核对后升级为 DIRTY_RESERVED 脏数据拒判。
                () -> assertEquals(Verdict.REJECT, overReserved.verdict()));
    }

    private static PartsSnapshot valid2(Integer onHand, Integer reserved) {
        return row("0088005", onHand, reserved, "城东库·A区·1号架", "SN-EXAMPLE-001", "A", "BS-200",
                "WO-EXAMPLE-001", "EQ-EXAMPLE-001", "2026-01-01", "2026-12-31",
                "示例医疗", "HT-EXAMPLE-001", "");
    }

    @Test
    @DisplayName("超长合同号（400 字）：不截断，出处保留完整原值")
    void longFieldIsNotTruncated() {
        String longContract = "HT-BOUNDARY-400-".concat("超长合同号字段不截断校验".repeat(32));
        assertTrue(longContract.length() >= 400, "样例本身要够长：" + longContract.length());
        PartsSnapshot s = row("0088005", 2, 1, "城东库·A区·1号架", "SN-EXAMPLE-001", "A", "BS-200",
                "WO-EXAMPLE-001", "EQ-EXAMPLE-001", "2026-01-01", "2026-12-31",
                "示例医疗", longContract, "");
        Conclusion c = judge(request("0088005", 1), List.of(s));
        assertEquals(Verdict.ACCEPT, c.verdict(), c.detail());
        SourceRef ref = c.evidenceRefs().stream()
                .filter(r -> "合同号".equals(r.field())).findFirst().orElseThrow();
        assertEquals(longContract, ref.rawValue(), "出处必须保留完整原值");
    }

    @Test
    @DisplayName("多后缀并存：同件号两行后缀不同 → 显式判不出并列候选，不取第一条")
    void multiSuffixCoexistenceIsUnresolved() {
        PartsSnapshot a = row("0088005", 2, 1, "城东库·A区·1号架", "SN-EXAMPLE-001", "A", "BS-200",
                "WO-EXAMPLE-001", "EQ-EXAMPLE-001", "2026-01-01", "2026-12-31",
                "示例医疗", "HT-EXAMPLE-001", "");
        PartsSnapshot b = row("0088005", 1, 0, "城南库·B区·2号架", "SN-EXAMPLE-001", "B", "BS-200",
                "WO-EXAMPLE-001", "EQ-EXAMPLE-001", "2026-01-01", "2026-12-31",
                "示例医疗", "HT-EXAMPLE-001", "");
        Conclusion c = judge(request("0088005", 1), List.of(a, b));
        assertAll(
                () -> assertEquals(Verdict.UNRESOLVED, c.verdict()),
                () -> assertEquals(ReasonCode.AMBIGUOUS_SKU, c.reason()),
                () -> assertTrue(c.detail().contains("2 行"), c.detail()),
                () -> assertTrue(c.evidenceRefs().size() >= 3, "候选行出处都要列出"));
    }

    @Test
    @DisplayName("GB18030 生僻字货位：原样保真且往返一致")
    void gb18030LocationSurvives() {
        String rare = "城东库·龘区·靐号架";
        PartsSnapshot s = row("0088005", 2, 1, rare, "SN-EXAMPLE-001", "A", "BS-200",
                "WO-EXAMPLE-001", "EQ-EXAMPLE-001", "2026-01-01", "2026-12-31",
                "示例医疗", "HT-EXAMPLE-001", "");
        Conclusion c = judge(request("0088005", 1), List.of(s));
        Charset gb = Charset.forName("GB18030");
        assertAll(
                () -> assertEquals(Verdict.ACCEPT, c.verdict(), c.detail()),
                () -> assertEquals(rare, c.location()),
                () -> assertEquals(rare, new String(rare.getBytes(gb), gb), "GB18030 往返逐字相同"));
    }

    @Test
    @DisplayName("序列号缺失：拒判点名，不当成一致")
    void missingSerialIsRejected() {
        PartsSnapshot s = row("0088005", 2, 1, "城东库·A区·1号架", "", "A", "BS-200",
                "WO-EXAMPLE-001", "EQ-EXAMPLE-001", "2026-01-01", "2026-12-31",
                "示例医疗", "HT-EXAMPLE-001", "");
        Conclusion c = judge(request("0088005", 1), List.of(s));
        assertAll(
                () -> assertEquals(Verdict.REJECT, c.verdict()),
                () -> assertEquals(ReasonCode.SERIAL_MISMATCH, c.reason()));
    }

    @Test
    @DisplayName("保修缺失：判不出并点名缺哪个字段，不自动写回")
    void missingWarrantyIsUnresolved() {
        PartsSnapshot s = row("0088005", 2, 1, "城东库·A区·1号架", "SN-EXAMPLE-001", "A", "BS-200",
                "WO-EXAMPLE-001", "EQ-EXAMPLE-001", "", "2026-12-31",
                "示例医疗", "HT-EXAMPLE-001", "");
        Conclusion c = judge(request("0088005", 1), List.of(s));
        assertAll(
                () -> assertEquals(Verdict.UNRESOLVED, c.verdict()),
                () -> assertEquals(ReasonCode.WARRANTY_RANGE_MISSING, c.reason()),
                () -> assertTrue(c.missingFields().contains("warrantyFrom")),
                () -> assertFalse(c.detail().isBlank()));
    }
}