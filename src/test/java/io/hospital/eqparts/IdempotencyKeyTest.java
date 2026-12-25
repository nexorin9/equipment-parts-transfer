package io.hospital.eqparts;

import io.hospital.eqparts.writeback.IdempotencyKey;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * R7 幂等键验收（Task 6）：sha256(woNo|sku|batchKey)，
 * 同输入永远同键，与时间戳 / 重试次数无关；输入缺失直接抛错。
 */
class IdempotencyKeyTest {

    /** 独立计算的黄金向量（python hashlib.sha256），防实现漂移。 */
    private static final String GOLDEN_VECTOR_INPUT = "WO-EXAMPLE-001|0088005|B1";
    private static final String GOLDEN_VECTOR =
            "8ad6132a476fe02f78269dbe2c1ff9861ef4fc733d88f8792ee83f8297af1a81";

    @Test
    @DisplayName("黄金向量：同输入得到独立计算的 sha256")
    void matchesGoldenVector() {
        assertEquals(GOLDEN_VECTOR, IdempotencyKey.generate("WO-EXAMPLE-001", "0088005", "B1"));
    }

    @Test
    @DisplayName("稳定性：100 次重投同一键；batchKey 不同则键不同")
    void keyIsStableAndBatchSensitive() {
        String first = IdempotencyKey.generate("WO-EXAMPLE-001", "0088005", "B1");
        for (int i = 0; i < 100; i++) {
            assertEquals(first, IdempotencyKey.generate("WO-EXAMPLE-001", "0088005", "B1"),
                    "同 (woNo, sku, batchKey) 必须同键");
        }
        assertNotEquals(first, IdempotencyKey.generate("WO-EXAMPLE-001", "0088005", "B2"));
        assertNotEquals(first, IdempotencyKey.generate("WO-EXAMPLE-002", "0088005", "B1"));
        assertNotEquals(first, IdempotencyKey.generate("WO-EXAMPLE-001", "0088006", "B1"));
    }

    @Test
    @DisplayName("与时间无关：两次生成之间即使经过等待，键不变")
    void keyDoesNotDependOnTime() throws InterruptedException {
        String before = IdempotencyKey.generate("WO-EXAMPLE-003", "0077001", "DRAFT-1-v1");
        Thread.sleep(50);
        String after = IdempotencyKey.generate("WO-EXAMPLE-003", "0077001", "DRAFT-1-v1");
        assertEquals(before, after);
    }

    @Test
    @DisplayName("输入缺失：woNo / sku / batchKey 任一为空直接抛错，不生成键")
    void missingInputThrows() {
        assertAll(
                () -> assertThrows(IllegalArgumentException.class,
                        () -> IdempotencyKey.generate(null, "0088005", "B1")),
                () -> assertThrows(IllegalArgumentException.class,
                        () -> IdempotencyKey.generate("  ", "0088005", "B1")),
                () -> assertThrows(IllegalArgumentException.class,
                        () -> IdempotencyKey.generate("WO-1", "", "B1")),
                () -> assertThrows(IllegalArgumentException.class,
                        () -> IdempotencyKey.generate("WO-1", "0088005", null)),
                () -> assertThrows(IllegalArgumentException.class,
                        () -> IdempotencyKey.batchKeyOf("DRAFT-1", 0)));
    }

    @Test
    @DisplayName("批次键：draftNo + 版本号，重投沿用不换")
    void batchKeyComposition() {
        assertEquals("DRAFT-1-v2", IdempotencyKey.batchKeyOf("DRAFT-1", 2));
        assertEquals(IdempotencyKey.generate("WO-1", "S-1", "DRAFT-1-v1"),
                IdempotencyKey.generate("WO-1", "S-1", "DRAFT-1-v1"));
    }
}