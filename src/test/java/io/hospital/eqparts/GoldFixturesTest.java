package io.hospital.eqparts;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.hospital.eqparts.fixtures.StressSnapshotWriter;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 金标准夹具验收（Task 4）：
 * 用例数 ≥50、负样本占比 ≥50%、六必填字段齐全、case_id 唯一、
 * provenance 非空、is_negative 与 expected_verdict 一致；
 * 压力集与金标准物理分离，生成器白名单拒绝越界写入。
 */
class GoldFixturesTest {

    private static final Path GOLD_FILE = Path.of("tests/gold/gold-cases.json");
    private static final Path STRESS_DIR = Path.of("tests/stress");
    private static final ObjectMapper MAPPER = new ObjectMapper();

    private static JsonNode gold;

    @BeforeAll
    static void loadGold() throws Exception {
        assertTrue(Files.exists(GOLD_FILE), "金标准夹具必须存在：" + GOLD_FILE.toAbsolutePath());
        gold = MAPPER.readTree(Files.readString(GOLD_FILE, StandardCharsets.UTF_8));
    }

    @Test
    @DisplayName("金标准：总数 ≥50 且负样本占比 ≥50%（打印两个数字）")
    void goldCountsMeetThreshold() {
        JsonNode cases = gold.get("cases");
        int total = cases.size();
        int negatives = 0;
        Set<String> ids = new HashSet<>();
        for (JsonNode c : cases) {
            assertTrue(ids.add(c.get("case_id").asText()), "case_id 重复：" + c.get("case_id").asText());
            if (c.get("is_negative").asBoolean()) {
                negatives++;
            }
        }
        double ratio = (double) negatives / total;
        System.out.println("[gold] 用例总数=" + total + " 负样本=" + negatives
                + " 占比=" + String.format("%.1f%%", ratio * 100));
        assertAll(
                () -> assertTrue(total >= 50, "用例总数 " + total + " < 50"),
                () -> assertTrue(ratio >= 0.50, "负样本占比 " + ratio + " < 50%"));
    }

    @Test
    @DisplayName("金标准：每例六必填字段齐全、provenance 非空、负样本定义一致")
    void everyCaseIsComplete() {
        for (JsonNode c : gold.get("cases")) {
            String id = c.get("case_id").asText();
            assertAll(id, () -> {
                for (String field : new String[]{"case_id", "scope", "input", "expected_verdict",
                        "expected_basis", "is_negative", "provenance"}) {
                    assertTrue(c.has(field) && !c.get(field).isNull(), id + " 缺字段 " + field);
                }
                String verdict = c.get("expected_verdict").asText();
                assertTrue(Set.of("ACCEPT", "REJECT", "UNRESOLVED").contains(verdict),
                        id + " expected_verdict 非法：" + verdict);
                boolean isNeg = c.get("is_negative").asBoolean();
                assertEquals(isNeg, !"ACCEPT".equals(verdict),
                        id + " is_negative 必须等于 (verdict != ACCEPT)");
                JsonNode prov = c.get("provenance");
                for (String key : new String[]{"annotator", "arbitrator", "source_doc_class"}) {
                    assertTrue(prov.has(key) && !prov.get(key).asText().isBlank(),
                            id + " provenance 缺 " + key);
                }
                assertTrue(prov.get("annotator").asText().contains("人工"),
                        id + " provenance 标注人字段必须标明人工");
                JsonNode input = c.get("input");
                assertTrue(input.has("request") && input.has("inventory")
                                && input.get("inventory").size() > 0,
                        id + " input 必须含 request 与非空 inventory");
            });
        }
    }

    @Test
    @DisplayName("压力集：与金标准物理分离，生成器确定性可重跑，白名单拒绝越界")
    void stressSetIsSeparatedAndDeterministic() throws Exception {
        Map<String, Object> manifest = StressSnapshotWriter.writeDefault();
        int count = (int) manifest.get("count");
        String sha = (String) manifest.get("sha256");
        System.out.println("[stress] 条数=" + count + " sha256=" + sha);
        assertAll(
                () -> assertTrue(count >= 300, "压力集条数 " + count + " < 300"),
                () -> assertTrue(Files.exists(STRESS_DIR.resolve(StressSnapshotWriter.DATA_FILE))),
                () -> assertTrue(Files.exists(STRESS_DIR.resolve(StressSnapshotWriter.MANIFEST_FILE))));

        // 物理分离：两个目录路径不同，且压力集文件不在 gold 目录内。
        assertNotEquals(STRESS_DIR.toAbsolutePath().normalize(),
                Path.of("tests/gold").toAbsolutePath().normalize());

        // 确定性：同 seed 重跑，sha256 必须一致。
        Map<String, Object> again = StressSnapshotWriter.writeDefault();
        assertEquals(sha, again.get("sha256"), "同 seed 重跑 sha256 必须一致");

        // 白名单：试图写进 gold 目录必须直接抛错。
        Path goldDir = Path.of("tests/gold");
        assertThrows(IllegalStateException.class,
                () -> StressSnapshotWriter.write(goldDir, 10, StressSnapshotWriter.SEED),
                "生成器不得触碰 tests/gold");
        assertThrows(IllegalStateException.class,
                () -> StressSnapshotWriter.write(Path.of("tests/out"), 10, StressSnapshotWriter.SEED),
                "生成器只允许写 tests/stress");
    }

    @Test
    @DisplayName("压力集生成后金标准文件未被改动（mtime 与内容不变）")
    void stressGenerationDoesNotTouchGold() throws Exception {
        String before = Files.readString(GOLD_FILE, StandardCharsets.UTF_8);
        long mtimeBefore = Files.getLastModifiedTime(GOLD_FILE).toMillis();
        StressSnapshotWriter.writeDefault();
        assertAll(
                () -> assertEquals(before, Files.readString(GOLD_FILE, StandardCharsets.UTF_8)),
                () -> assertEquals(mtimeBefore, Files.getLastModifiedTime(GOLD_FILE).toMillis()));
        assertFalse(before.isBlank());
    }
}