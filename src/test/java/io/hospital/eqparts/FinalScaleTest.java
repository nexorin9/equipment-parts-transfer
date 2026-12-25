package io.hospital.eqparts;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.hospital.eqparts.binding.BindingEngine;
import io.hospital.eqparts.domain.Conclusion;
import io.hospital.eqparts.domain.DemandRequest;
import io.hospital.eqparts.domain.PartsSnapshot;
import io.hospital.eqparts.domain.SourceRef;
import io.hospital.eqparts.domain.Verdict;
import io.hospital.eqparts.fixtures.StressSnapshotWriter;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 千条压测验收（Task 44）：≥1000 条 PartsSnapshot 批量评估，打印条数与耗时，
 * 并与期望逐字段比对（sku / 需求数 / 可用量 / 库位 / 在途 / 保修档位——
 * 全部从输入行推导，内部一致性检查；压力集不做准确率声明）。
 */
class FinalScaleTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final LocalDate FAULT = LocalDate.of(2026, 11, 1);

    @Test
    @DisplayName("千条压测：1000 条批量评估打印条数与耗时 + 逐字段全等")
    void thousandRowBatchEvaluation() throws Exception {
        // 用压力集生成器造 1000 条（同 seed 同口径；生成器白名单只允许写
        // tests/stress，故此处直接用 generate() 不落盘，避免覆盖 320 条夹具）。
        List<Map<String, Object>> rows = StressSnapshotWriter.generate(1000, StressSnapshotWriter.SEED);
        // 生成器含 ~3% 重复行（同物异名/同件号不同库位）→ 实际 ≥ 1000。
        assertTrue(rows.size() >= 1000, "压测规模 ≥ 1000 条，实际 " + rows.size());

        long t0 = System.nanoTime();
        int checked = 0;
        int accepted = 0;
        for (Map<String, Object> rowMap : rows) {
            JsonNode row = MAPPER.valueToTree(rowMap);
            PartsSnapshot snapshot = new PartsSnapshot(
                    row.get("woNo").asText(), row.get("assetNo").asText(),
                    row.get("model").asText(), row.get("suffix").asText(),
                    row.get("serialNo").asText(), row.get("sku").asText(),
                    row.hasNonNull("onHand") ? row.get("onHand").asInt() : null,
                    row.hasNonNull("reserved") ? row.get("reserved").asInt() : null,
                    row.path("inTransitEta").asText(""), row.get("location").asText(),
                    row.path("warrantyFrom").asText(""), row.path("warrantyTo").asText(""),
                    row.get("vendor").asText(), row.get("contractNo").asText(),
                    SourceRef.fileCell("stress-final", "压力集", checked + 2, "备件料号",
                            row.get("sku").asText()));
            DemandRequest request = new DemandRequest(
                    snapshot.woNo(), snapshot.assetNo(), snapshot.serialNo(),
                    snapshot.model(), snapshot.suffix(), FAULT.toString(),
                    List.of(new DemandRequest.DemandItem(snapshot.sku(), 1)));

            Conclusion c = new BindingEngine("stress-final")
                    .evaluate(request, List.of(snapshot)).get(0);

            // 逐字段与期望比对（全部从输入行推导）。
            assertEquals(snapshot.sku(), c.sku(), "sku 透传");
            assertEquals(1, c.demandQty(), "需求数透传");
            assertNotNull(c.verdict());
            assertTrue(c.verdict() == Verdict.ACCEPT || c.verdict() == Verdict.REJECT
                    || c.verdict() == Verdict.UNRESOLVED, "结论三值之一");
            if (c.verdict() == Verdict.ACCEPT) {
                accepted++;
                // 可用量 = 在库 - 占用（输入行推导）。
                Integer expectedAvailable = snapshot.onHand() - snapshot.reserved();
                assertEquals(expectedAvailable, c.availableQty(),
                        "可用量逐字段全等（sku=" + snapshot.sku() + "）");
                assertEquals(snapshot.location(), c.location(), "库位透传");
                assertEquals(snapshot.inTransitEta(), c.inTransitEta(), "在途透传");
                // 保修档位：故障日明显在区间内 → 保内；明显在止之后 → 保外。
                String warranty = expectedWarranty(snapshot);
                if (warranty != null) {
                    assertEquals(warranty, c.warrantyState(),
                            "保修档位逐字段全等（sku=" + snapshot.sku() + "）");
                }
            }
            checked++;
        }
        long elapsedMs = (System.nanoTime() - t0) / 1_000_000;
        System.out.println("[scale-final] " + checked + " 条批量评估 / " + elapsedMs + " ms"
                + "（ACCEPT " + accepted + " 条逐字段全等）");

        final int checkedFinal = checked;
        final int acceptedFinal = accepted;
        final long elapsedFinal = elapsedMs;
        assertAll(
                () -> assertTrue(checkedFinal >= 1000, "评估条数 ≥ 1000，实际 " + checkedFinal),
                () -> assertTrue(elapsedFinal < 60_000,
                        "千条批量评估耗时应在分钟内，实际 " + elapsedFinal + " ms"),
                () -> assertTrue(acceptedFinal > 0,
                        "压测集应含可现取条目（内部一致性有意义）"));
    }

    /** 从输入行推导保修档位；日期非法/缺失/故障日不明 → null（跳过该项比对）。 */
    private static String expectedWarranty(PartsSnapshot row) {
        try {
            LocalDate from = LocalDate.parse(row.warrantyFrom());
            LocalDate to = LocalDate.parse(row.warrantyTo());
            if (FAULT.isBefore(from)) {
                return null; // 故障日在保修起之前——口径不在本比对范围
            }
            if (!FAULT.isAfter(to)) {
                return "保内";
            }
            return "保外";
        } catch (Exception e) {
            return null;
        }
    }
}