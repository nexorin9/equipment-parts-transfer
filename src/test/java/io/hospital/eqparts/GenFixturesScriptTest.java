package io.hospital.eqparts;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 合成样例与压力集生成器验收（Task 24）：--count 500 精确条数 + 打印条数与 sha256、
 * 同 seed 重跑逐字节一致、--offline 回落提示、白名单拒绝越界写入且金标准目录
 * 文件数与 mtime 不变、GB18030 变体生僻字保真、脏值构成比例落 manifest。
 */
class GenFixturesScriptTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private record RunResult(int exit, String stdout, String stderr) {
    }

    private static RunResult runScript(String... args) throws Exception {
        List<String> command = new ArrayList<>();
        command.add("node");
        command.add("scripts/gen-fixtures.mjs");
        command.addAll(List.of(args));
        ProcessBuilder pb = new ProcessBuilder(command);
        pb.directory(Path.of("").toAbsolutePath().toFile());
        pb.redirectErrorStream(false);
        Process process = pb.start();
        String out;
        String err;
        try (BufferedReader r = new BufferedReader(
                new InputStreamReader(process.getInputStream(), StandardCharsets.UTF_8));
             BufferedReader e = new BufferedReader(
                     new InputStreamReader(process.getErrorStream(), StandardCharsets.UTF_8))) {
            out = r.lines().collect(Collectors.joining("\n"));
            err = e.lines().collect(Collectors.joining("\n"));
        }
        int code = process.waitFor();
        return new RunResult(code, out, err);
    }

    @Test
    @DisplayName("--count 500：精确 500 条 + 打印条数与 sha256 + manifest 落盘")
    void generatesExactlyCountRows() throws Exception {
        RunResult run = runScript("--count", "500", "--offline");
        assertAll(
                () -> assertEquals(0, run.exit(), run.stderr),
                () -> assertTrue(run.stdout().contains("生成 500 条"), run.stdout()),
                () -> assertTrue(run.stdout().contains("sha256(json)"), run.stdout()),
                () -> assertTrue(run.stdout().contains("离线生成"), "默认离线生成并打印提示"));

        JsonNode manifest = MAPPER.readTree(
                Files.readString(Path.of("reports/fixtures-manifest.json"), StandardCharsets.UTF_8));
        assertAll(
                () -> assertEquals(500, manifest.get("count").asInt(), "manifest 条数 = 500"),
                () -> assertTrue(manifest.get("seed").asInt() == 20261123),
                () -> assertTrue(manifest.get("offline").asBoolean()),
                () -> assertTrue(manifest.get("files").size() >= 2,
                        "json + csv 必记 sha256（gb18030 变体视 python 可用性追加）"));

        JsonNode snapshots = MAPPER.readTree(
                Files.readString(Path.of("tests/stress/gen-snapshots.json"), StandardCharsets.UTF_8));
        assertEquals(500, snapshots.size(), "压力集精确 500 条（重复行占额不追加）");
    }

    @Test
    @DisplayName("同 seed 重跑：sha256 完全一致（逐字节可复现）")
    void sameSeedProducesIdenticalBytes() throws Exception {
        RunResult first = runScript("--count", "300", "--seed", "777", "--offline");
        assertEquals(0, first.exit(), first.stderr);
        String sha1 = first.stdout().lines()
                .filter(l -> l.contains("sha256(json)")).findFirst().orElseThrow()
                .substring(first.stdout().lines()
                        .filter(l -> l.contains("sha256(json)")).findFirst().orElseThrow()
                        .indexOf('=') + 2);

        RunResult second = runScript("--count", "300", "--seed", "777", "--offline");
        assertEquals(0, second.exit(), second.stderr);
        String sha2 = second.stdout().lines()
                .filter(l -> l.contains("sha256(json)")).findFirst().orElseThrow()
                .substring(second.stdout().lines()
                        .filter(l -> l.contains("sha256(json)")).findFirst().orElseThrow()
                        .indexOf('=') + 2);
        assertEquals(sha1, sha2, "同 seed 重跑 sha256 必须完全一致");

        // 不同 seed → 不同 sha256（生成器真的在用 seed）。
        RunResult third = runScript("--count", "300", "--seed", "888", "--offline");
        String sha3 = third.stdout().lines()
                .filter(l -> l.contains("sha256(json)")).findFirst().orElseThrow()
                .substring(third.stdout().lines()
                        .filter(l -> l.contains("sha256(json)")).findFirst().orElseThrow()
                        .indexOf('=') + 2);
        assertFalse(sha1.equals(sha3), "不同 seed 必须产出不同数据");
    }

    @Test
    @DisplayName("白名单校验：拒绝写 tests/gold，且金标准目录文件数与 mtime 不变")
    void whitelistRejectsGoldWrites() throws Exception {
        Path goldDir = Path.of("tests/gold");
        int filesBefore;
        long mtimeBefore;
        try (var stream = Files.list(goldDir)) {
            filesBefore = (int) stream.count();
        }
        mtimeBefore = Files.getLastModifiedTime(goldDir.resolve("gold-cases.json")).toMillis();

        RunResult run = runScript("--count", "10", "--out", "tests/gold");
        assertAll(
                () -> assertFalse(run.exit() == 0, "越界写入必须非零退出"),
                () -> assertTrue(run.stdout().contains("白名单校验拒绝")
                        || run.stderr().contains("白名单校验拒绝"),
                        "要给出可读拒绝原因：" + run.stdout() + run.stderr()),
                () -> assertTrue(run.stdout().contains("金标准") || run.stderr().contains("金标准")));

        try (var stream = Files.list(goldDir)) {
            assertEquals(filesBefore, (int) stream.count(), "金标准目录文件数不得变");
        }
        assertEquals(mtimeBefore,
                Files.getLastModifiedTime(goldDir.resolve("gold-cases.json")).toMillis(),
                "金标准文件 mtime 不得变");
        assertFalse(Files.exists(goldDir.resolve("gen-snapshots.json")),
                "生成器不得在 gold 目录留下产物");
    }

    @Test
    @DisplayName("GB18030 变体：生僻字货位字节级保真（Java GB18030 解码含龘/靐）")
    void gb18030VariantPreservesRareCharacters() throws Exception {
        runScript("--count", "500", "--offline");
        Path gb = Path.of("tests/stress/gen-dirty-gb18030.csv");
        assertTrue(Files.exists(gb), "本机有 python，GB18030 变体应生成");
        byte[] bytes = Files.readAllBytes(gb);
        String decoded = new String(bytes, Charset.forName("GB18030"));
        // 500 条里生僻字货位比例 10% → 至少一条含龘或靐。
        assertTrue(decoded.contains("龘") || decoded.contains("靐"),
                "GB18030 解码后应含生僻字货位");
        // GB18030 字节与 UTF-8 字节不同（编码真的换了），但解码后内容逐字保真。
        byte[] utf8Bytes = Files.readAllBytes(Path.of("tests/stress/gen-dirty.csv"));
        String utf8 = new String(utf8Bytes, StandardCharsets.UTF_8);
        assertFalse(java.util.Arrays.equals(bytes, utf8Bytes),
                "GB18030 变体字节应与 UTF-8 主文件不同");
        assertEquals(utf8, decoded, "GB18030 解码后应与原文逐字相同（保真）");
    }

    @Test
    @DisplayName("脏值构成比例落 manifest 且在参数表声明范围内")
    void dirtyCompositionIsRecorded() throws Exception {
        runScript("--count", "500", "--offline");
        JsonNode manifest = MAPPER.readTree(
                Files.readString(Path.of("reports/fixtures-manifest.json"), StandardCharsets.UTF_8));
        JsonNode ratio = manifest.get("dirtyComposition");
        assertAll(
                () -> assertEquals(0.08, ratio.get("reservedMissing").asDouble(), 1e-9),
                () -> assertEquals(0.04, ratio.get("onHandNegative").asDouble(), 1e-9),
                () -> assertEquals(0.06, ratio.get("skuLeadingZeroLost").asDouble(), 1e-9),
                () -> assertEquals(0.05, ratio.get("warrantyMissing").asDouble(), 1e-9),
                () -> assertEquals(0.03, ratio.get("reservedGreaterThanOnHand").asDouble(), 1e-9),
                () -> assertEquals(0.12, ratio.get("inTransitPresent").asDouble(), 1e-9),
                () -> assertEquals(0.10, ratio.get("rareCharLocation").asDouble(), 1e-9),
                () -> assertEquals(0.02, ratio.get("longContractNo").asDouble(), 1e-9),
                () -> assertEquals(0.02, ratio.get("fullWidthAssetNo").asDouble(), 1e-9),
                () -> assertEquals(0.03, ratio.get("duplicateRow").asDouble(), 1e-9),
                () -> assertTrue(manifest.get("note").asText().contains("不得用于任何准确率声明"),
                        "manifest 必须带数据纪律声明"));

        // 实际生成数据里脏值形态可见（抽验：存在负在库 / 缺失占用 / 前导零丢失件号）。
        JsonNode snapshots = MAPPER.readTree(
                Files.readString(Path.of("tests/stress/gen-snapshots.json"), StandardCharsets.UTF_8));
        boolean hasNegative = false, hasMissingReserved = false, hasStrippedSku = false;
        for (JsonNode s : snapshots) {
            if (s.get("onHand").asInt() < 0) hasNegative = true;
            if (s.get("reserved").isNull()) hasMissingReserved = true;
            String sku = s.get("sku").asText();
            if (sku.matches("\\d+") && !sku.startsWith("0")) hasStrippedSku = true;
        }
        final boolean neg = hasNegative;
        final boolean missing = hasMissingReserved;
        final boolean stripped = hasStrippedSku;
        assertAll(
                () -> assertTrue(neg, "应有负在库行"),
                () -> assertTrue(missing, "应有占用缺失行"),
                () -> assertTrue(stripped, "应有前导零丢失件号"));
    }

    @Test
    @DisplayName("--fetch 断网回落：拉取失败自动回落本地生成并打印提示")
    void fetchFallsBackOffline() throws Exception {
        // example.invalid 必然解析失败 → 回落本地生成。
        RunResult run = runScript("--count", "50", "--fetch",
                "--fetch-url", "https://example.invalid/device-catalog.csv");
        assertAll(
                () -> assertEquals(0, run.exit(), run.stderr()),
                () -> assertTrue(run.stdout().contains("回落") || run.stdout().contains("失败"),
                        "要打印回落提示：" + run.stdout()),
                () -> assertTrue(run.stdout().contains("生成 50 条"), run.stdout()));
    }
}