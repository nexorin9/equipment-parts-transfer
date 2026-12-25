package io.hospital.eqparts.fixtures;

import com.fasterxml.jackson.databind.ObjectMapper;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;

/**
 * 压力集生成器（Task 4）：确定性合成数百条 PartsSnapshot 行，写入 tests/stress/。
 *
 * <p>纪律（CLAUDE.md Phase 4 硬约束 5）：
 * <ul>
 *   <li>只允许写 {@code tests/stress/}；写入路径越过该目录（尤其 tests/gold/）直接抛错退出；</li>
 *   <li>压力集是生成数据，只做规模与鲁棒性验证，<b>永远不得用于任何准确率声明</b>；</li>
 *   <li>金标准（tests/gold/）必须人工标注，本类与它物理分离；</li>
 *   <li>固定 seed（{@value #SEED}）→ 同输入逐字节一致输出（可重跑）。</li>
 * </ul>
 *
 * <p>脏值注入比例写进 manifest（{@code tests/stress/manifest.json}）：
 * 缺占用、负在库、前导零丢失、保修缺失、脏占用、在途、生僻字库位、
 * 超长合同号、全角资产号、重复行 —— 都是院内导出真实会有的毛病。
 */
public final class StressSnapshotWriter {

    public static final long SEED = 20261123L;
    public static final int DEFAULT_COUNT = 320;
    public static final String DATA_FILE = "stress-snapshots.json";
    public static final String MANIFEST_FILE = "manifest.json";
    public static final String STRESS_DIR = "tests/stress";
    public static final String GOLD_DIR = "tests/gold";

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private StressSnapshotWriter() {
    }

    /** 生成并落盘；返回 manifest 内容（含条数与 sha256）。越界写入直接抛错。 */
    public static Map<String, Object> write(Path stressDir, int count, long seed) throws Exception {
        Path resolved = stressDir.toAbsolutePath().normalize();
        // 白名单校验：只允许 tests/stress，绝不触碰 tests/gold 或任何其他目录。
        if (resolved.getFileName() == null || !resolved.getFileName().toString().equals("stress")) {
            throw new IllegalStateException("压力集生成器只允许写 tests/stress 目录，实际：" + resolved);
        }
        if (resolved.toString().replace('\\', '/').contains("/gold")) {
            throw new IllegalStateException("禁止写入金标准目录：" + resolved);
        }
        Files.createDirectories(resolved);

        List<Map<String, Object>> rows = generate(count, seed);
        String json = MAPPER.writerWithDefaultPrettyPrinter().writeValueAsString(rows);
        Path dataFile = resolved.resolve(DATA_FILE);
        Files.writeString(dataFile, json, StandardCharsets.UTF_8);

        String sha256 = sha256Of(json.getBytes(StandardCharsets.UTF_8));
        Map<String, Object> manifest = new LinkedHashMap<>();
        manifest.put("generatedBy", "io.hospital.eqparts.fixtures.StressSnapshotWriter");
        manifest.put("seed", seed);
        manifest.put("count", rows.size());
        manifest.put("dataFile", DATA_FILE);
        manifest.put("sha256", sha256);
        manifest.put("dirtyComposition", dirtyComposition());
        manifest.put("note", "压力集为确定性生成数据，只做规模与鲁棒性验证，不得用于任何准确率声明；金标准见 tests/gold/（人工标注）。");
        Files.writeString(resolved.resolve(MANIFEST_FILE),
                MAPPER.writerWithDefaultPrettyPrinter().writeValueAsString(manifest), StandardCharsets.UTF_8);
        return manifest;
    }

    /** 测试入口：在默认 tests/stress 下生成（固定 seed 与条数，可重跑）。 */
    public static Map<String, Object> writeDefault() throws Exception {
        return write(Path.of(STRESS_DIR), DEFAULT_COUNT, SEED);
    }

    /** 脏值构成比例（写进 manifest，机检可核对）。 */
    private static Map<String, Object> dirtyComposition() {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("reservedMissing", 0.08);
        m.put("onHandNegative", 0.04);
        m.put("skuLeadingZeroLost", 0.06);
        m.put("warrantyMissing", 0.05);
        m.put("reservedGreaterThanOnHand", 0.03);
        m.put("inTransitPresent", 0.12);
        m.put("rareCharLocation", 0.10);
        m.put("longContractNo", 0.02);
        m.put("fullWidthAssetNo", 0.02);
        m.put("duplicateRow", 0.03);
        return m;
    }

    public static List<Map<String, Object>> generate(int count, long seed) {
        Random rnd = new Random(seed);
        List<Map<String, Object>> rows = new ArrayList<>(count);
        String[] models = {"BS-200", "XS-800", "CL-1200"};
        String[] suffixes = {"A", "B", "C"};
        String[] locations = {
                "城东库·A区·1号架", "城东库·A区·2号架", "城南库·B区·3号架",
                "城北库·C区·1号架", "城东库·龘区·靐号架"
        };
        String[] vendors = {"示例医疗", "示例医疗设备有限公司", ""};
        String longContract = "HT-STRESS-SUPERLONG-" + "压力集超长合同号不截断校验样例".repeat(12);

        for (int i = 0; i < count; i++) {
            Map<String, Object> row = newRow(rnd, models, suffixes, locations, vendors, longContract, i);
            rows.add(row);
            // 重复行：约 3% 的行再复制一份（不同库位），测去重与候选歧义。
            if (rnd.nextDouble() < 0.03) {
                Map<String, Object> dup = new LinkedHashMap<>(row);
                dup.put("location", locations[rnd.nextInt(locations.length)]);
                rows.add(dup);
            }
        }
        return rows;
    }

    private static Map<String, Object> newRow(
            Random rnd, String[] models, String[] suffixes, String[] locations,
            String[] vendors, String longContract, int i) {
        Map<String, Object> row = new LinkedHashMap<>();
        String woNo = "WO-STRESS-" + (1000 + i / 3);
        String assetNo = "EQ-STRESS-" + String.format("%04d", 100 + i);
        if (rnd.nextDouble() < 0.02) {
            assetNo = toFullWidth(assetNo);
        }
        row.put("woNo", woNo);
        row.put("assetNo", assetNo);
        row.put("model", models[rnd.nextInt(models.length)]);
        row.put("suffix", suffixes[rnd.nextInt(suffixes.length)]);
        row.put("serialNo", "SN-STRESS-" + String.format("%05d", i));

        String sku = String.format("00%05d", 88000 + rnd.nextInt(40));
        if (rnd.nextDouble() < 0.06) {
            sku = sku.replaceFirst("^0+", ""); // 前导零丢失
        }
        row.put("sku", sku);

        Integer onHand = rnd.nextInt(9);
        if (rnd.nextDouble() < 0.04) {
            onHand = -rnd.nextInt(3) - 1; // 负在库
        }
        row.put("onHand", onHand);

        Integer reserved = null;
        double roll = rnd.nextDouble();
        if (roll < 0.08) {
            reserved = null; // 占用缺失
        } else if (roll < 0.11) {
            reserved = (onHand == null ? 2 : onHand) + rnd.nextInt(3) + 1; // 脏占用：占用 > 在库
        } else {
            reserved = rnd.nextInt(Math.max(1, onHand == null ? 4 : onHand + 1));
        }
        row.put("reserved", reserved);

        row.put("inTransitEta", rnd.nextDouble() < 0.12
                ? "2026-1" + (1 + rnd.nextInt(8)) + "-1" + rnd.nextInt(9)
                : "");
        row.put("location", locations[rnd.nextInt(locations.length)]);

        if (rnd.nextDouble() < 0.05) {
            row.put("warrantyFrom", ""); // 保修缺失
            row.put("warrantyTo", "");
        } else {
            row.put("warrantyFrom", "2026-01-01");
            row.put("warrantyTo", "2026-12-31");
        }
        row.put("vendor", vendors[rnd.nextInt(vendors.length)]);
        row.put("contractNo", rnd.nextDouble() < 0.02 ? longContract : "HT-STRESS-" + (10000 + i));
        return row;
    }

    private static String toFullWidth(String s) {
        StringBuilder sb = new StringBuilder();
        for (char c : s.toCharArray()) {
            if (c >= '!' && c <= '~') {
                sb.append((char) (c + 0xFEE0));
            } else {
                sb.append(c);
            }
        }
        return sb.toString();
    }

    private static String sha256Of(byte[] bytes) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            return HexFormat.of().formatHex(digest.digest(bytes));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    public static void main(String[] args) throws Exception {
        int count = args.length > 0 ? Integer.parseInt(args[0]) : DEFAULT_COUNT;
        Map<String, Object> manifest = write(Path.of(STRESS_DIR), count, SEED);
        System.out.println("压力集已生成：" + STRESS_DIR + "/" + DATA_FILE);
        System.out.println("  条数   = " + manifest.get("count"));
        System.out.println("  sha256 = " + manifest.get("sha256"));
        System.out.println("  seed   = " + manifest.get("seed"));
    }
}