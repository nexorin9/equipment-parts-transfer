package io.hospital.eqparts;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.hospital.eqparts.adapters.FileDeliveryAdapter;
import io.hospital.eqparts.domain.Conclusion;
import io.hospital.eqparts.domain.DispatchDraft;
import io.hospital.eqparts.domain.PartsSnapshot;
import io.hospital.eqparts.domain.ReasonCode;
import io.hospital.eqparts.domain.Verdict;
import io.hospital.eqparts.fixtures.PartsExportFixtureWriter;
import io.hospital.eqparts.slice.VerticalSlice;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 竖切验收：真实形态导出 → 带依据的绑定判定 → 落盘草稿。
 */
class VerticalSliceTest {

    private static final Path SAMPLES = Path.of("tests/samples");
    private static final Path EXPORT = SAMPLES.resolve(PartsExportFixtureWriter.EXPORT_FILE);
    private static final Path REQUEST = SAMPLES.resolve(PartsExportFixtureWriter.REQUEST_FILE);
    private static final Path OUT = Path.of("out/dispatch-draft.json");

    private static DispatchDraft draft;

    @BeforeAll
    static void runSlice() throws Exception {
        PartsExportFixtureWriter.writeIfMissing(SAMPLES);
        draft = new VerticalSlice().run(REQUEST, EXPORT, OUT);
    }

    private static Map<String, Conclusion> bySku() {
        return draft.conclusions().stream()
                .collect(Collectors.toMap(Conclusion::sku, Function.identity(), (a, b) -> a, java.util.LinkedHashMap::new));
    }

    @Test
    @DisplayName("竖切：真实导出 → 7 条带依据的判定 → 草稿落盘")
    void sliceProducesAnchoredVerdicts() {
        assertTrue(Files.exists(OUT), "草稿必须落盘：" + OUT.toAbsolutePath());
        assertEquals(7, draft.summary().total());
        assertEquals(1, draft.summary().accept());
        assertEquals(6, draft.summary().reject());
        assertEquals(0, draft.summary().unresolved());

        Conclusion ok = bySku().get("0088005");
        assertNotNull(ok, "应有件号 0088005 的结论");
        assertAll(
                () -> assertEquals(Verdict.ACCEPT, ok.verdict()),
                () -> assertEquals(ReasonCode.BINDING_CONFIRMED, ok.reason()),
                () -> assertEquals(1, ok.availableQty()),
                () -> assertEquals("保内", ok.warrantyState()),
                () -> assertEquals("城东库·龘区·靐号架", ok.location()),
                () -> assertEquals("2026-12-05", ok.inTransitEta()));
    }

    @Test
    @DisplayName("每条结论都带出处（源文件 + 行号 + 原文字段值）")
    void everyConclusionCarriesEvidenceRefs() {
        for (Conclusion c : draft.conclusions()) {
            assertFalse(c.evidenceRefs().isEmpty(), "结论 " + c.sku() + " 必须带出处");
            for (var ref : c.evidenceRefs()) {
                assertNotNull(ref.sourceFile(), "出处必须有源文件");
                assertFalse(ref.field().isBlank(), "出处必须有字段名");
                assertNotNull(ref.rawValue(), "出处必须有原值");
                assertTrue(ref.row() > 0 || ref.sheet() == null,
                        "文件型出处必须带行号：" + ref.display());
            }
        }
    }

    @Test
    @DisplayName("件号前导零丢失：报出来，不静默补零")
    void dirtySkuIsReportedNotNormalized() {
        Conclusion c = bySku().get("0088001");
        assertAll(
                () -> assertEquals(Verdict.REJECT, c.verdict()),
                () -> assertEquals(ReasonCode.SKU_LEADING_ZERO_LOST, c.reason()),
                () -> assertTrue(c.dirtyFields().contains("sku")),
                () -> assertTrue(c.detail().contains("88001"), "要点出导出里的原值：" + c.detail()));
    }

    @Test
    @DisplayName("在库量为空：点名缺哪个字段，不静默当 0")
    void missingFieldIsRejectedNotDefaulted() {
        Conclusion c = bySku().get("0088002");
        assertAll(
                () -> assertEquals(Verdict.REJECT, c.verdict()),
                () -> assertEquals(ReasonCode.MISSING_ON_HAND, c.reason()),
                () -> assertTrue(c.missingFields().contains("onHand")),
                () -> assertTrue(c.missingFields().contains("reserved")));
    }

    @Test
    @DisplayName("可用量为零：拒绝，不把在库当可用")
    void zeroAvailableIsRejected() {
        Conclusion c = bySku().get("0088003");
        assertAll(
                () -> assertEquals(Verdict.REJECT, c.verdict()),
                () -> assertEquals(ReasonCode.NO_AVAILABLE_QTY, c.reason()));
    }

    @Test
    @DisplayName("资产编号与工单不符：拒判并点名不符字段")
    void assetMismatchIsRejected() {
        for (String sku : List.of("0088010", "0088011", "0088012")) {
            Conclusion c = bySku().get(sku);
            assertEquals(Verdict.REJECT, c.verdict(), sku + " 应判为拒判");
            assertEquals(ReasonCode.ASSET_MISMATCH, c.reason(), sku + " 应为资产不符");
            assertTrue(c.detail().contains("EQ-EXAMPLE-002"), sku + " 应点出实际资产编号");
        }
    }

    @Test
    @DisplayName("生僻字货位名原样保真，且是 GB18030 能编码的字符")
    void rareLocationSurvivesRoundTrip() throws Exception {
        List<PartsSnapshot> snapshots = new FileDeliveryAdapter().read(EXPORT);
        PartsSnapshot hit = snapshots.stream()
                .filter(s -> PartsExportFixtureWriter.RARE_LOCATION.equals(s.location()))
                .findFirst()
                .orElseThrow(() -> new AssertionError("生僻字货位名没解析出来"));

        Charset gb18030 = Charset.forName("GB18030");
        byte[] encoded = hit.location().getBytes(gb18030);
        assertEquals(hit.location(), new String(encoded, gb18030), "GB18030 往返必须逐字相同");
        assertTrue(hit.location().contains("龘"), "生僻字必须保留：" + hit.location());
    }

    @Test
    @DisplayName("超长字段不截断")
    void longFieldIsNotTruncated() {
        List<PartsSnapshot> snapshots = new FileDeliveryAdapter().read(EXPORT);
        PartsSnapshot hit = snapshots.stream()
                .filter(s -> PartsExportFixtureWriter.LONG_CONTRACT_NO.equals(s.contractNo()))
                .findFirst()
                .orElseThrow(() -> new AssertionError("超长合同号没解析出来"));
        assertEquals(PartsExportFixtureWriter.LONG_CONTRACT_NO.length(), hit.contractNo().length());
    }

    @Test
    @DisplayName("写回闸门未开，本轮外发调用为 0")
    void submitGateIsClosed() {
        assertAll(
                () -> assertFalse(draft.submitGate().open(), "未经逐条勾选不得开闸"),
                () -> assertEquals(0, draft.submitGate().externalCalls()),
                () -> assertTrue(draft.submitGate().reason().contains("未通过判定")));
    }

    @Test
    @DisplayName("落盘草稿是合法 JSON，含证据面板与出处")
    void draftFileIsReadable() throws IOException {
        JsonNode node = new ObjectMapper().readTree(Files.readString(OUT, StandardCharsets.UTF_8));
        assertAll(
                () -> assertTrue(node.get("conclusions").size() > 0),
                () -> assertEquals(7, node.get("summary").get("total").asInt()),
                () -> assertEquals(1, node.get("summary").get("accept").asInt()),
                () -> assertEquals(0, node.get("submitGate").get("externalCalls").asInt()));
        JsonNode firstRef = node.get("conclusions").get(0).get("evidenceRefs").get(0);
        assertTrue(firstRef.has("sourceFile") && firstRef.has("row") && firstRef.has("field"));
    }

    @Test
    @DisplayName("README 骨架与关注区块齐备")
    void readmeScaffoldIsComplete() throws IOException {
        Path readme = Path.of("README.md");
        assertTrue(Files.exists(readme), "README.md 必须存在于项目子目录");
        assertTrue(Files.exists(Path.of("qrcode.jpg")), "qrcode.jpg 必须与 README 同目录");
        String text = Files.readString(readme, StandardCharsets.UTF_8);
        long sections = text.lines().filter(l -> l.startsWith("## ")).count();
        assertAll(
                () -> assertTrue(sections >= 12, "## 章节数应 ≥ 12，实际 " + sections),
                () -> assertTrue(text.contains("## 关注我们")),
                () -> assertTrue(text.contains("![关注我们](qrcode.jpg)")));
    }
}
