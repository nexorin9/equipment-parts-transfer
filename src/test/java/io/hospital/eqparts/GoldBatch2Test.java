package io.hospital.eqparts;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.hospital.eqparts.binding.BindingEngine;
import io.hospital.eqparts.domain.Conclusion;
import io.hospital.eqparts.domain.DemandRequest;
import io.hospital.eqparts.domain.PartsSnapshot;
import io.hospital.eqparts.domain.SourceRef;
import io.hospital.eqparts.gold.GoldMatrixRunner;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 金标准第二批验收（Task 43，gold v2）：42 例人工标注（负 26 ≥ 60%）、
 * 逐例与判定内核结论一致（正样本 ACCEPT / 负样本 REJECT 或 UNRESOLVED + 原因码）、
 * provenance 双人标注 + 主管仲裁且标明「人工」、与 tests/stress 字段指纹零重复、
 * 合并累计 ≥ 90 例且负占比 ≥ 50%。
 */
class GoldBatch2Test {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final Path BATCH2 = Path.of("tests/gold/batch-2.json");
    private static final Path BATCH1 = Path.of("tests/gold/gold-cases.json");
    private static final Path STRESS = Path.of("tests/stress/stress-snapshots.json");

    private static String fp(JsonNode row) {
        return String.join("|",
                row.path("sku").asText(""),
                row.hasNonNull("onHand") ? String.valueOf(row.get("onHand").asInt()) : "null",
                row.hasNonNull("reserved") ? String.valueOf(row.get("reserved").asInt()) : "null",
                row.path("model").asText(""),
                row.path("suffix").asText(""),
                row.path("inTransitEta").asText(""));
    }

    @Test
    @DisplayName("第二批规模与标注纪律：≥40 例、负 ≥24（≥60%）、case_id 唯一、provenance 双人+仲裁+人工")
    void batch2ScaleAndAnnotationDiscipline() throws Exception {
        JsonNode doc = MAPPER.readTree(Files.readString(BATCH2, StandardCharsets.UTF_8));
        JsonNode cases = doc.get("cases");
        // 负样本数循环外预计算（lambda 内不得修改捕获变量）。
        int negativesCount = 0;
        for (JsonNode c : cases) {
            if (c.get("is_negative").asBoolean()) {
                negativesCount++;
            }
        }
        final int negatives = negativesCount;
        Set<String> ids = new HashSet<>();
        for (JsonNode c : cases) {
            String id = c.get("case_id").asText();
            assertAll(
                    () -> assertTrue(ids.add(id), "case_id 重复：" + id),
                    () -> assertNotNull(c.get("expected_basis")),
                    () -> assertFalse(c.get("expected_basis").asText().isBlank(), id + " 缺依据"),
                    () -> {
                        JsonNode prov = c.get("provenance");
                        assertTrue(prov.get("annotator").asText().contains("人工"),
                                id + " 标注人须标明人工");
                        assertTrue(prov.get("annotator").asText().contains("与"),
                                id + " 须双人独立标注");
                        assertTrue(prov.get("arbitrator").asText().contains("人工"),
                                id + " 仲裁人须标明人工");
                        assertTrue(prov.get("source_doc_class").asText().contains("非生成器产出"),
                                id + " 须注明非生成器产出");
                    },
                    () -> {
                        boolean isNeg = c.get("is_negative").asBoolean();
                        String verdict = c.get("expected_verdict").asText();
                        if (isNeg) {
                            assertFalse("ACCEPT".equals(verdict), id + " 负样本期望不能是 ACCEPT");
                        } else {
                            assertEquals("ACCEPT", verdict, id + " 正样本期望必须 ACCEPT");
                        }
                    });
        }
        assertAll(
                () -> assertTrue(cases.size() >= 40, "第二批 ≥ 40 例，实际 " + cases.size()),
                () -> assertTrue(negatives >= 24, "负样本 ≥ 24，实际 " + negatives),
                () -> assertTrue((double) negatives / cases.size() >= 0.60,
                        "负样本占比 ≥ 60%，实际 " + Math.round(negatives * 1000.0 / cases.size()) / 10.0 + "%"));
    }

    @Test
    @DisplayName("合并口径：累计 ≥ 90 例且负样本占比 ≥ 50%（两批合并）")
    void mergedScaleMeetsThresholds() throws Exception {
        JsonNode b1 = MAPPER.readTree(Files.readString(BATCH1, StandardCharsets.UTF_8));
        JsonNode b2 = MAPPER.readTree(Files.readString(BATCH2, StandardCharsets.UTF_8));
        int total = b1.get("cases").size() + b2.get("cases").size();
        int negativesCount = 0;
        for (JsonNode doc : List.of(b1, b2)) {
            for (JsonNode c : doc.get("cases")) {
                if (c.get("is_negative").asBoolean()) {
                    negativesCount++;
                }
            }
        }
        final int negatives = negativesCount;
        System.out.println("[gold-merged] 累计 " + total + " 例 · 负样本 " + negatives
                + " · 占比 " + Math.round(negatives * 1000.0 / total) / 10.0 + "%");
        assertAll(
                () -> assertTrue(total >= 90, "累计 ≥ 90 例，实际 " + total),
                () -> assertTrue((double) negatives / total >= 0.50,
                        "负占比 ≥ 50%，实际 " + Math.round(negatives * 1000.0 / total) / 10.0 + "%"));
    }

    @Test
    @DisplayName("与 tests/stress 字段指纹零重复（新增样例不得与压力集内容重复）")
    void noFingerprintOverlapWithStress() throws Exception {
        Set<String> stressFps = new HashSet<>();
        JsonNode stress = MAPPER.readTree(Files.readString(STRESS, StandardCharsets.UTF_8));
        JsonNode stressRows = stress.isArray() ? stress
                : stress.has("snapshots") ? stress.get("snapshots") : stress.get("rows");
        for (JsonNode row : stressRows) {
            stressFps.add(fp(row));
        }
        JsonNode b2 = MAPPER.readTree(Files.readString(BATCH2, StandardCharsets.UTF_8));
        int overlap = 0;
        for (JsonNode c : b2.get("cases")) {
            for (JsonNode row : c.get("input").get("inventory")) {
                if (stressFps.contains(fp(row))) {
                    overlap++;
                }
            }
        }
        assertEquals(0, overlap, "第二批与压力集指纹重复 " + overlap + " 处");
        assertTrue(stressFps.size() >= 300, "压力集规模前置（≥300 行）");
    }

    @Test
    @DisplayName("逐例与判定内核一致：42 例 expected_verdict（负样本含原因码）全部对得上")
    void everyCaseMatchesEngine() throws Exception {
        JsonNode doc = MAPPER.readTree(Files.readString(BATCH2, StandardCharsets.UTF_8));
        int matched = 0;
        for (JsonNode c : doc.get("cases")) {
            String id = c.get("case_id").asText();
            DemandRequest request =
                    MAPPER.treeToValue(c.get("input").get("request"), DemandRequest.class);
            List<PartsSnapshot> inventory = new java.util.ArrayList<>();
            int lineNo = 0;
            for (JsonNode row : c.get("input").get("inventory")) {
                PartsSnapshot base = MAPPER.treeToValue(row, PartsSnapshot.class);
                SourceRef ref = SourceRef.fileCell("batch-2.json", "gold", ++lineNo,
                        "备件料号", base.sku());
                inventory.add(new PartsSnapshot(
                        base.woNo(), base.assetNo(), base.model(), base.suffix(),
                        base.serialNo(), base.sku(), base.onHand(), base.reserved(),
                        base.inTransitEta(), base.location(), base.warrantyFrom(),
                        base.warrantyTo(), base.vendor(), base.contractNo(), ref));
            }
            io.hospital.eqparts.binding.AlternativeMatrix matrix =
                    GoldMatrixRunner.readAlternatives(c.get("input").get("alternatives"));
            java.util.Map<String, List<io.hospital.eqparts.binding.StockConflictChecker.StockReading>>
                    sources = GoldMatrixRunner.readStockSources(c.get("input").get("sources"),
                            request.items().get(0).sku());

            List<Conclusion> conclusions =
                    new BindingEngine("batch-2.json", matrix, sources).evaluate(request, inventory);
            assertEquals(request.items().size(), conclusions.size(), id + " 结论条数");
            Conclusion product = conclusions.get(0);
            String expectedVerdict = c.get("expected_verdict").asText();
            String expectedReason = c.has("expected_reason") && !c.get("expected_reason").isNull()
                    ? c.get("expected_reason").asText() : null;
            assertAll(
                    () -> assertEquals(expectedVerdict, product.verdict().name(),
                            id + " verdict 不符：detail=" + product.detail()),
                    () -> {
                        if (expectedReason != null) {
                            assertEquals(expectedReason, product.reason().name(),
                                    id + " reason 不符");
                        }
                    });
            matched++;
        }
        assertEquals(42, matched, "42 例逐例过内核");
        System.out.println("[gold-batch2] " + matched + " 例与判定内核逐例一致");
    }
}