package io.hospital.eqparts;

import io.hospital.eqparts.binding.AlternativeMatrix;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.LocalDate;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 替代件兼容矩阵验收（Task 17，binding v3）：判定算子六档 + 三条边界用例 +
 * 历史换件记录检索。核心纪律：没有证据就不判兼容；兼容结论必须带 evidenceRefs。
 */
class AlternativeMatrixTest {

    private static final LocalDate AS_OF = LocalDate.of(2026, 11, 1);

    private static AlternativeMatrix.Candidate candidate(String sku, AlternativeMatrix.Evidence... evidences) {
        return new AlternativeMatrix.Candidate(sku, "0088005", List.of(evidences));
    }

    private static AlternativeMatrix.Evidence declaration(String date) {
        return new AlternativeMatrix.Evidence(AlternativeMatrix.EvidenceType.MANIFEST_DECLARATION,
                "备件目录·厂商兼容声明页", LocalDate.parse(date), false, null);
    }

    private static AlternativeMatrix.Evidence swap(String date) {
        return new AlternativeMatrix.Evidence(AlternativeMatrix.EvidenceType.HISTORICAL_SWAP,
                "WO-EXAMPLE-结案记录", LocalDate.parse(date), false, null);
    }

    private static AlternativeMatrix.Evidence note() {
        return new AlternativeMatrix.Evidence(AlternativeMatrix.EvidenceType.CATALOG_NOTE,
                "备件目录备注·仅规格相近", LocalDate.parse("2026-05-01"), false, null);
    }

    private final AlternativeMatrix matrix = new AlternativeMatrix();

    @Test
    @DisplayName("厂商兼容声明（年限内）→ COMPATIBLE 且带证据出处")
    void declarationMeansCompatible() {
        AlternativeMatrix.Judgment j = matrix.judge(candidate("0088005-GB", declaration("2026-01-10")), AS_OF);
        assertAll(
                () -> assertEquals(AlternativeMatrix.Compatibility.COMPATIBLE, j.compatibility()),
                () -> assertFalse(j.evidenceRefs().isEmpty(), "兼容结论必须带 evidenceRefs"),
                () -> assertTrue(j.handlingHint().contains("人工选型"), "仍标待人工选型，不自动写回"));
    }

    @Test
    @DisplayName("≥2 次历史实际换件且无反例 → COMPATIBLE")
    void twoSwapsMeanCompatible() {
        AlternativeMatrix.Judgment j = matrix.judge(
                candidate("0088005-GB", swap("2024-03-15"), swap("2025-07-20")), AS_OF);
        assertEquals(AlternativeMatrix.Compatibility.COMPATIBLE, j.compatibility());
        assertEquals(2, j.evidenceRefs().size());
    }

    @Test
    @DisplayName("仅 1 次历史换件 → UNVERIFIED（证据不足，不判兼容）")
    void singleSwapIsUnverified() {
        AlternativeMatrix.Judgment j = matrix.judge(candidate("0088005-GB", swap("2025-07-20")), AS_OF);
        assertAll(
                () -> assertEquals(AlternativeMatrix.Compatibility.UNVERIFIED, j.compatibility()),
                () -> assertTrue(j.handlingHint().contains("人工选型")));
    }

    @Test
    @DisplayName("仅目录备注 → UNVERIFIED（备注不构成兼容证据）")
    void catalogNoteIsUnverified() {
        AlternativeMatrix.Judgment j = matrix.judge(candidate("0088005-GB", note()), AS_OF);
        assertAll(
                () -> assertEquals(AlternativeMatrix.Compatibility.UNVERIFIED, j.compatibility()),
                () -> assertTrue(j.detail().contains("备注"), j.detail()));
    }

    @Test
    @DisplayName("装不上/返修反例 → INCOMPATIBLE 并附反例定位")
    void counterExampleMeansIncompatible() {
        AlternativeMatrix.Evidence bad = new AlternativeMatrix.Evidence(
                AlternativeMatrix.EvidenceType.HISTORICAL_SWAP,
                "WO-EXAMPLE-051 结案记录", LocalDate.parse("2024-03-15"), true,
                "WO-EXAMPLE-077 返修记录·装不上退回");
        AlternativeMatrix.Judgment j = matrix.judge(candidate("0088005-GB", bad), AS_OF);
        assertAll(
                () -> assertEquals(AlternativeMatrix.Compatibility.INCOMPATIBLE, j.compatibility()),
                () -> assertTrue(j.detail().contains("WO-EXAMPLE-077"), "要附反例定位：" + j.detail()));
    }

    @Test
    @DisplayName("反例优先于声明：矛盾证据降级 INCOMPATIBLE")
    void counterExampleBeatsDeclaration() {
        AlternativeMatrix.Judgment j = matrix.judge(
                candidate("0088005-GB", declaration("2026-01-10"),
                        new AlternativeMatrix.Evidence(AlternativeMatrix.EvidenceType.HISTORICAL_SWAP,
                                "WO-EXAMPLE-051", LocalDate.parse("2024-03-15"), true,
                                "WO-EXAMPLE-077 返修")), AS_OF);
        assertEquals(AlternativeMatrix.Compatibility.INCOMPATIBLE, j.compatibility());
    }

    @Test
    @DisplayName("证据超出有效年限（>5 年）→ UNVERIFIED 标「历史参考 · 需核实」")
    void expiredEvidenceIsUnverified() {
        AlternativeMatrix.Judgment j = matrix.judge(
                candidate("0088005-GB", swap("2019-01-05"), swap("2019-08-20")), AS_OF);
        assertAll(
                () -> assertEquals(AlternativeMatrix.Compatibility.UNVERIFIED, j.compatibility()),
                () -> assertTrue(j.expired()),
                () -> assertTrue(j.detail().contains("历史参考"), j.detail()));
    }

    @Test
    @DisplayName("无任何证据 → UNRESOLVED 并给「需人工选型」建议")
    void noEvidenceIsUnresolved() {
        AlternativeMatrix.Judgment j = matrix.judge(candidate("0088005-GB"), AS_OF);
        assertAll(
                () -> assertEquals(AlternativeMatrix.Compatibility.UNRESOLVED, j.compatibility()),
                () -> assertTrue(j.handlingHint().contains("人工选型")));
    }

    @Test
    @DisplayName("边界：同后缀两替代件各自独立判定，judgeBest 取兼容者")
    void sameSuffixTwoCandidatesJudgedIndependently() {
        matrix.add(candidate("0088005-GB", declaration("2026-01-10")));
        matrix.add(candidate("0088005-B", swap("2025-06-01")));

        AlternativeMatrix.Judgment gb = matrix.judge(matrix.candidatesFor("0088005").get(0), AS_OF);
        AlternativeMatrix.Judgment b = matrix.judge(matrix.candidatesFor("0088005").get(1), AS_OF);
        AlternativeMatrix.Judgment best = matrix.judgeBest("0088005", AS_OF);
        assertAll(
                () -> assertEquals(AlternativeMatrix.Compatibility.COMPATIBLE, gb.compatibility()),
                () -> assertEquals(AlternativeMatrix.Compatibility.UNVERIFIED, b.compatibility(),
                        "单次换件不牵连判兼容"),
                () -> assertNotNull(best),
                () -> assertEquals("0088005-GB", best.candidate().sku(), "judgeBest 取有证据的候选"));
    }

    @Test
    @DisplayName("边界：judgeBest 全不足时并列候选，不静默取第一条")
    void judgeBestListsAllWhenNoneCompatible() {
        matrix.add(candidate("0088005-GB", note()));
        matrix.add(candidate("0088005-B", swap("2025-06-01")));
        AlternativeMatrix.Judgment best = matrix.judgeBest("0088005", AS_OF);
        assertAll(
                () -> assertEquals(AlternativeMatrix.Compatibility.UNVERIFIED, best.compatibility()),
                () -> assertTrue(best.detail().contains("0088005-GB")
                        && best.detail().contains("0088005-B"), "候选要并列列出：" + best.detail()));
    }

    @Test
    @DisplayName("历史换件检索：机型+后缀+现象关键词命中 → 证据矩阵；不命中 → 无证据")
    void historySearchBuildsMatrix() {
        List<AlternativeMatrix.PastSwapOrder> orders = List.of(
                new AlternativeMatrix.PastSwapOrder("WO-EXAMPLE-051", "2024-03-15",
                        "BS-200", "A", "泵管漏水", "0088005-GB", "城南库·B区·3号架", false),
                new AlternativeMatrix.PastSwapOrder("WO-EXAMPLE-063", "2025-07-20",
                        "BS-200", "A", "泵管更换", "0088005-GB", "城东库·A区·1号架", false),
                new AlternativeMatrix.PastSwapOrder("WO-EXAMPLE-077", "2024-11-02",
                        "BS-200", "A", "泵管异响", "0088005-GB", "城东库·A区·1号架", true),
                new AlternativeMatrix.PastSwapOrder("WO-EXAMPLE-088", "2025-02-10",
                        "BS-200", "B", "泵管漏水", "0088005-B", "城东库·A区·2号架", false),
                new AlternativeMatrix.PastSwapOrder("WO-EXAMPLE-099", "2025-05-06",
                        "XS-800", "A", "泵管漏水", "0077001-GB", "城南库·B区·1号架", false));

        // 命中：BS-200 A + 泵管 → 0088005-GB 三条（含一条反例）→ INCOMPATIBLE（反例优先）。
        AlternativeMatrix m = AlternativeMatrix.fromHistory(
                "0088005", "BS-200", "A", "泵管", orders);
        AlternativeMatrix.Judgment j = m.judgeBest("0088005", AS_OF);
        assertAll(
                () -> assertNotNull(j),
                () -> assertEquals("0088005-GB", j.candidate().sku()),
                () -> assertEquals(3, j.candidate().evidences().size(), "同件号三条记录合并为一个候选"),
                () -> assertEquals(AlternativeMatrix.Compatibility.INCOMPATIBLE, j.compatibility(),
                        "有装不上反例 → 降级"),
                () -> assertTrue(j.detail().contains("WO-EXAMPLE-077"), "反例定位可点回"));

        // 不同后缀不串：BS-200 B 的历史不会进 A 的矩阵。
        AlternativeMatrix mSuffix = AlternativeMatrix.fromHistory(
                "0088005", "BS-200", "B", "泵管", orders);
        assertAll(
                () -> assertEquals(1, mSuffix.all().size()),
                () -> assertEquals("0088005-B", mSuffix.all().get(0).sku()));

        // 无历史 → 明确无证据，不编造。
        AlternativeMatrix mNone = AlternativeMatrix.fromHistory(
                "0088005", "CL-1200", "A", "泵管", orders);
        assertTrue(mNone.all().isEmpty(), "无同构历史时返回空矩阵，不编造相似案例");
    }

    @Test
    @DisplayName("证据强度等级随类型落盘：声明级·强 / 历史换件级·中 / 备注级·弱")
    void strengthLevelsAreDeclared() {
        assertAll(
                () -> assertEquals("声明级·强",
                        AlternativeMatrix.EvidenceType.MANIFEST_DECLARATION.strength()),
                () -> assertEquals("历史换件级·中",
                        AlternativeMatrix.EvidenceType.HISTORICAL_SWAP.strength()),
                () -> assertEquals("备注级·弱",
                        AlternativeMatrix.EvidenceType.CATALOG_NOTE.strength()));
    }
}