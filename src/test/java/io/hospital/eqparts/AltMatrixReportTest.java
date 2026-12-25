package io.hospital.eqparts;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.hospital.eqparts.gold.AltMatrixReport;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 替代件矩阵报告验收（Task 17）：reports/alt-matrix.json 落盘、
 * COMPATIBLE 全带 evidenceRefs、目录备注类全判 UNVERIFIED、重跑一致。
 */
class AltMatrixReportTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    @Test
    @DisplayName("alt-matrix.json：金标准 scope3 + 三条边界用例，摘要纪律全过")
    void altMatrixReportIsWrittenAndDisciplined() throws Exception {
        Map<String, Object> first = AltMatrixReport.build(Path.of("tests/gold/gold-cases.json"));
        Map<String, Object> second = AltMatrixReport.build(Path.of("tests/gold/gold-cases.json"));
        assertEquals(MAPPER.writeValueAsString(first), MAPPER.writeValueAsString(second),
                "重跑必须得到同一份报告（无时间戳）");

        Path out = Path.of("reports/alt-matrix.json");
        Files.createDirectories(out.getParent());
        Files.writeString(out, MAPPER.writerWithDefaultPrettyPrinter().writeValueAsString(first),
                StandardCharsets.UTF_8);
        assertTrue(Files.exists(out));

        JsonNode doc = MAPPER.readTree(Files.readString(out, StandardCharsets.UTF_8));
        JsonNode entries = doc.get("entries");
        assertAll(
                () -> assertEquals(8, entries.size(), "金标准 scope3 五例 + 边界三例"),
                () -> assertTrue(doc.get("summary").get("compatibleAllCarryRefs").asBoolean(),
                        "COMPATIBLE 结论必须全部带 evidenceRefs"),
                () -> assertTrue(doc.get("summary").get("catalogNoteAllUnverified").asBoolean(),
                        "目录备注类候选必须全判 UNVERIFIED 而非 COMPATIBLE"));

        // 金标准五例的判定与人工标注一致（A15/A16 COMPATIBLE→ACCEPT；
        // N22/N24 UNVERIFIED→UNRESOLVED；N23 INCOMPATIBLE→REJECT）。
        for (JsonNode entry : entries) {
            if (!"gold-scope3".equals(entry.get("source").asText())) {
                continue;
            }
            String caseId = entry.get("case_id").asText();
            String compatibility = entry.get("candidates").get(0).get("compatibility").asText();
            String expected = entry.get("expected_verdict").asText();
            switch (caseId) {
                case "GOLD-A15", "GOLD-A16" -> assertAll(
                        () -> assertEquals("COMPATIBLE", compatibility, caseId),
                        () -> assertEquals("ACCEPT", expected));
                case "GOLD-N22", "GOLD-N24" -> assertAll(
                        () -> assertEquals("UNVERIFIED", compatibility, caseId),
                        () -> assertEquals("UNRESOLVED", expected));
                case "GOLD-N23" -> assertAll(
                        () -> assertEquals("INCOMPATIBLE", compatibility, caseId),
                        () -> assertEquals("REJECT", expected));
                default -> assertFalse(true, "未预期的用例：" + caseId);
            }
        }

        // 边界三例：同后缀独立判定 / 矛盾反例优先 / 过期需核实。
        JsonNode sameSuffix = findEntry(entries, "BOUNDARY-SAME-SUFFIX");
        assertAll(
                () -> assertEquals("COMPATIBLE",
                        sameSuffix.get("candidates").get(0).get("compatibility").asText()),
                () -> assertEquals("UNVERIFIED",
                        sameSuffix.get("candidates").get(1).get("compatibility").asText()));
        JsonNode conflict = findEntry(entries, "BOUNDARY-CONFLICT");
        assertEquals("INCOMPATIBLE", conflict.get("candidates").get(0).get("compatibility").asText());
        JsonNode expired = findEntry(entries, "BOUNDARY-EXPIRED");
        assertAll(
                () -> assertEquals("UNVERIFIED", expired.get("candidates").get(0).get("compatibility").asText()),
                () -> assertTrue(expired.get("candidates").get(0).get("expired").asBoolean()));
    }

    private static JsonNode findEntry(JsonNode entries, String caseId) {
        for (JsonNode e : entries) {
            if (caseId.equals(e.get("case_id").asText())) {
                return e;
            }
        }
        throw new AssertionError("缺边界用例：" + caseId);
    }
}