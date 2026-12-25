package io.hospital.eqparts.writeback;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;

/**
 * R7 幂等键生成（spec.md §2 外发字段规范 / §5「幂等 / 并发重试」维度）。
 *
 * <p>{@code Idempotency-Key = sha256(woNo|sku|batchKey)}：
 * 同一 (woNo, sku, batchKey) 永远得到同一个键 —— 与时间戳、重试次数、
 * 进程重启无关；对端凭该键保证重复递交只生成一张调拨单、返回同一回执号。
 *
 * <p>键的三个输入都不得为空：缺任何一个就说明递交单本身不完整，
 * 直接抛错，绝不生成「看起来合法」的键混过去。
 */
public final class IdempotencyKey {

    private IdempotencyKey() {
    }

    public static String generate(String woNo, String sku, String batchKey) {
        requireNonBlank(woNo, "woNo");
        requireNonBlank(sku, "sku");
        requireNonBlank(batchKey, "batchKey");
        String material = woNo + "|" + sku + "|" + batchKey;
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            return HexFormat.of().formatHex(digest.digest(material.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("JVM 必须支持 SHA-256", e);
        }
    }

    /**
     * 多件递交单的幂等键：件号按草稿条目顺序逗号连接。
     * 单件时与 {@link #generate} 逐字节一致（spec.md §2 公式的退化情形）；
     * 条目顺序变化 = 不同的键（拆单重投沿用原顺序，Task 38）。
     */
    public static String generateForDispatch(String woNo, java.util.List<String> skus, String batchKey) {
        requireNonBlank(woNo, "woNo");
        requireNonBlank(batchKey, "batchKey");
        if (skus == null || skus.isEmpty()) {
            throw new IllegalArgumentException("幂等键输入缺失：skus");
        }
        for (String sku : skus) {
            requireNonBlank(sku, "sku");
        }
        return generate(woNo, String.join(",", skus), batchKey);
    }

    /** 组装递交批次键（同一张调拨单的一个递交批次；重投沿用，不换）。 */
    public static String batchKeyOf(String draftNo, int version) {
        requireNonBlank(draftNo, "draftNo");
        if (version < 1) {
            throw new IllegalArgumentException("batchKey 版本号必须 ≥ 1：" + version);
        }
        return draftNo + "-v" + version;
    }

    private static void requireNonBlank(String value, String field) {
        if (value == null || value.trim().isEmpty()) {
            throw new IllegalArgumentException("幂等键输入缺失：" + field);
        }
    }
}