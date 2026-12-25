package io.hospital.eqparts.gateway;

import java.util.Map;

/**
 * 模型网关配置（spec.md §8：OpenAI-compatible 单一协议，院内自建网关 /
 * 本地模型 / 云服务共用同一配置面，不绑定厂商）。
 *
 * <p>凭据一律从环境变量读：$MODEL_BASE_URL / $MODEL_API_KEY / $MODEL_NAME /
 * $MODEL_TIMEOUT_MS / $MODEL_MAX_RETRIES / $MODEL_TOOL_MODE。
 * toString 掩码 API key —— 配置对象进日志也不泄漏。
 */
public record ModelGatewayConfig(
        String baseUrl,
        String apiKey,
        String model,
        int timeoutMs,
        int maxRetries,
        String toolMode) {

    public static ModelGatewayConfig fromEnvironment() {
        return fromEnvironment(System.getenv());
    }

    public static ModelGatewayConfig fromEnvironment(Map<String, String> env) {
        return new ModelGatewayConfig(
                env.getOrDefault("MODEL_BASE_URL", ""),
                env.getOrDefault("MODEL_API_KEY", ""),
                env.getOrDefault("MODEL_NAME", "qwen2.5-14b-instruct"),
                parseIntOr(env.get("MODEL_TIMEOUT_MS"), 15000),
                parseIntOr(env.get("MODEL_MAX_RETRIES"), 2),
                env.getOrDefault("MODEL_TOOL_MODE", "auto")); // auto / tools / json
    }

    public boolean configured() {
        return baseUrl != null && !baseUrl.isBlank()
                && apiKey != null && !apiKey.isBlank()
                && model != null && !model.isBlank();
    }

    /** 审计用：只记存在性与指纹前 4 位，绝不记明文（Task 33 配额计量同口径）。 */
    public String keyFingerprint() {
        if (apiKey == null || apiKey.isBlank()) {
            return "(未配置)";
        }
        return io.hospital.eqparts.audit.LocalStore.sha256(apiKey).substring(0, 4);
    }

    @Override
    public String toString() {
        return "ModelGatewayConfig[baseUrl=" + baseUrl
                + ", apiKey=***" + keyFingerprint() + "]"
                + ", model=" + model
                + ", timeoutMs=" + timeoutMs
                + ", maxRetries=" + maxRetries
                + ", toolMode=" + toolMode + "]";
    }

    private static int parseIntOr(String raw, int fallback) {
        if (raw == null || raw.isBlank()) {
            return fallback;
        }
        try {
            return Integer.parseInt(raw.trim());
        } catch (NumberFormatException e) {
            return fallback;
        }
    }
}