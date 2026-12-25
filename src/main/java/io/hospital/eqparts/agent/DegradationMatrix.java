package io.hospital.eqparts.agent;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;

/**
 * 降级矩阵（Task 26）：每级失败对应的动作**落盘为配置**
 * （config/degradation-matrix.json），矩阵可改而不必改代码。
 *
 * <ul>
 *   <li>RECOVERABLE：退避重试（上限可配，默认 2）→ 仍失败标「未取到」，绝不编造数值；</li>
 *   <li>FATAL：整轮停止 + 人可读原因（如凭据无效），错误不吞掉；</li>
 *   <li>PARTIAL：批量保留成功条目，失败条目单列并各带原因。</li>
 * </ul>
 */
public final class DegradationMatrix {

    public static final String DEFAULT_CONFIG_PATH = "config/degradation-matrix.json";

    private static final ObjectMapper MAPPER = new ObjectMapper();

    public record LevelConfig(
            FailureClass level,
            int maxRetries,
            List<String> actions,
            String finalAction) {
    }

    private final Map<FailureClass, LevelConfig> configs = new EnumMap<>(FailureClass.class);

    /** 工具契约违例计数（Task 28）：违例计入降级矩阵，可断言。 */
    private final java.util.concurrent.atomic.AtomicInteger contractViolations =
            new java.util.concurrent.atomic.AtomicInteger();

    private DegradationMatrix() {
    }

    /** 记一次契约违例（返回结构不合契约）。 */
    public void recordContractViolation(String tool) {
        contractViolations.incrementAndGet();
    }

    /** 契约违例累计次数。 */
    public int contractViolationCount() {
        return contractViolations.get();
    }

    /** 默认矩阵（与落盘配置同口径）。 */
    public static DegradationMatrix defaults() {
        DegradationMatrix m = new DegradationMatrix();
        m.configs.put(FailureClass.RECOVERABLE, new LevelConfig(FailureClass.RECOVERABLE, 2,
                List.of("backoff-retry", "switch-path", "mark-not-fetched"),
                "重试上限后标「未取到」（NOT_FETCHED），绝不编造数值"));
        m.configs.put(FailureClass.FATAL, new LevelConfig(FailureClass.FATAL, 0,
                List.of("stop-round", "human-readable-reason"),
                "整轮停止并输出可读原因（如凭据无效），错误不吞掉"));
        m.configs.put(FailureClass.PARTIAL, new LevelConfig(FailureClass.PARTIAL, 0,
                List.of("keep-success", "list-failures-separately"),
                "批量保留成功条目，失败条目单列并各带原因"));
        return m;
    }

    /** 从配置文件加载；文件不存在或解析失败 → 默认矩阵（不致命，留痕由调用方决定）。 */
    public static DegradationMatrix load(Path file) {
        DegradationMatrix defaults = defaults();
        if (file == null || !Files.exists(file)) {
            return defaults;
        }
        try {
            JsonNode root = MAPPER.readTree(Files.readString(file, StandardCharsets.UTF_8));
            for (FailureClass level : FailureClass.values()) {
                JsonNode node = root.get(level.name());
                if (node == null) {
                    continue;
                }
                int maxRetries = node.hasNonNull("maxRetries") ? node.get("maxRetries").asInt()
                        : defaults.configs.get(level).maxRetries();
                List<String> actions = new ArrayList<>();
                if (node.has("actions") && node.get("actions").isArray()) {
                    node.get("actions").forEach(a -> actions.add(a.asText()));
                }
                String finalAction = node.hasNonNull("finalAction")
                        ? node.get("finalAction").asText()
                        : defaults.configs.get(level).finalAction();
                defaults.configs.put(level, new LevelConfig(level, maxRetries,
                        List.copyOf(actions), finalAction));
            }
            return defaults;
        } catch (IOException e) {
            return defaults;
        }
    }

    public LevelConfig forClass(FailureClass level) {
        return configs.get(level);
    }

    public int maxRetries(FailureClass level) {
        LevelConfig c = configs.get(level);
        return c == null ? 0 : c.maxRetries();
    }
}