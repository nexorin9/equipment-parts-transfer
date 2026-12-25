package io.hospital.eqparts.agent;

import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;
import java.util.regex.PatternSyntaxException;

/**
 * 工具契约的入参 JSON Schema 与返回结构（Task 28，agent v5）。
 *
 * <p>模型只出工具调用，**参数 schema 由工具目录固定 —— 模型不得自造字段**；
 * 工具返回畸形也不能被当成结论。校验维度：类型 / 必填 / 枚举 / 长度 /
 * 件号与资产号格式（pattern）。任一不合即拒绝调用并返回可读原因。
 *
 * <p>无外部依赖：schema 用本包的轻量记录表达（不引 JSON Schema 库），
 * 自检时校验 required ⊆ properties、类型名已知、pattern 可编译。
 */
public final class ToolSchema {

    private ToolSchema() {
    }

    /** 单字段规格。 */
    public record PropertySpec(
            String type,
            Integer minLength,
            Integer maxLength,
            Long minimum,
            Long maximum,
            List<String> enumValues,
            String pattern,
            String description) {

        public static PropertySpec string(int maxLen) {
            return new PropertySpec("string", 1, maxLen, null, null, null, null, null);
        }

        /**
         * 可选字符串：允许空串（空 = 不过滤 / 未提供），只限上限。
         * Task 28 回归修复：warehouse 等可选过滤参数空串是合法值
         * （适配器按「空 = 不过滤」处理），minLength=1 会误拒。
         */
        public static PropertySpec optionalString(int maxLen) {
            return new PropertySpec("string", null, maxLen, null, null, null, null, null);
        }

        /** 件号 / 资产号格式：限定字符集 + 长度。 */
        public static PropertySpec codedString(String pattern, int maxLen) {
            return new PropertySpec("string", 1, maxLen, null, null, null, pattern, null);
        }

        public static PropertySpec integer() {
            return new PropertySpec("integer", null, null, null, null, null, null, null);
        }

        public static PropertySpec longText(int maxLen) {
            return new PropertySpec("string", 1, maxLen, null, null, null, null, null);
        }
    }

    /** 入参 schema：必填清单 + 字段规格表。 */
    public record InputSchema(List<String> required, Map<String, PropertySpec> properties) {

        /** 自检：required ⊆ properties、类型名已知、pattern 可编译。返回问题清单（空 = 通过）。 */
        public List<String> check() {
            java.util.ArrayList<String> out = new java.util.ArrayList<>();
            if (required == null || properties == null) {
                return List.of("required/properties 不能为空");
            }
            for (String key : required) {
                if (!properties.containsKey(key)) {
                    out.add("必填字段 " + key + " 未在 properties 声明");
                }
            }
            for (Map.Entry<String, PropertySpec> e : properties.entrySet()) {
                String type = e.getValue().type();
                if (!List.of("string", "integer", "number", "boolean", "array", "object")
                        .contains(type)) {
                    out.add(e.getKey() + " 类型名未知：" + type);
                }
                if (e.getValue().pattern() != null) {
                    try {
                        Pattern.compile(e.getValue().pattern());
                    } catch (PatternSyntaxException pse) {
                        out.add(e.getKey() + " pattern 不可编译：" + pse.getMessage());
                    }
                }
            }
            return List.copyOf(out);
        }
    }

    /** 返回结构契约：object（带必备键）/ array / scalar。 */
    public record ReturnShape(String kind, List<String> requiredKeys) {

        public static ReturnShape object(String... requiredKeys) {
            return new ReturnShape("object", List.of(requiredKeys));
        }

        public static ReturnShape array() {
            return new ReturnShape("array", List.of());
        }

        /** 自检：kind 已知。 */
        public List<String> check() {
            if (!List.of("object", "array", "scalar").contains(kind)) {
                return List.of("返回结构 kind 未知：" + kind);
            }
            return List.of();
        }
    }

    /**
     * 入参校验：任一不合返回可读原因；通过返回 null。
     * 未声明的多余字段忽略（向前兼容，不因模型多带字段而拒绝）。
     */
    public static String validate(InputSchema schema, Map<String, Object> args) {
        if (schema == null) {
            return null;
        }
        Map<String, Object> a = args == null ? Map.of() : args;
        for (String key : schema.required()) {
            Object v = a.get(key);
            if (v == null || (v instanceof String s && s.isBlank())) {
                return "缺必填字段 " + key;
            }
        }
        for (Map.Entry<String, Object> e : a.entrySet()) {
            PropertySpec spec = schema.properties().get(e.getKey());
            if (spec == null) {
                continue;
            }
            String reason = checkProperty(e.getKey(), e.getValue(), spec);
            if (reason != null) {
                return reason;
            }
        }
        return null;
    }

    private static String checkProperty(String key, Object value, PropertySpec spec) {
        switch (spec.type()) {
            case "string":
                if (!(value instanceof String s)) {
                    return key + " 应为字符串，实际是 " + typeName(value);
                }
                if (spec.minLength() != null && s.length() < spec.minLength()) {
                    return key + " 过短（至少 " + spec.minLength() + " 字符）";
                }
                if (spec.maxLength() != null && s.length() > spec.maxLength()) {
                    return key + " 过长（至多 " + spec.maxLength() + " 字符）";
                }
                if (spec.pattern() != null && !s.matches(spec.pattern())) {
                    return key + " 格式不符（应匹配 " + spec.pattern() + "）：" + s;
                }
                break;
            case "integer":
                if (!(value instanceof Integer) && !(value instanceof Long)) {
                    return key + " 应为整数，实际是 " + typeName(value) + "：" + value;
                }
                long iv = ((Number) value).longValue();
                if (spec.minimum() != null && iv < spec.minimum()) {
                    return key + " 小于下限 " + spec.minimum();
                }
                if (spec.maximum() != null && iv > spec.maximum()) {
                    return key + " 大于上限 " + spec.maximum();
                }
                break;
            case "number":
                if (!(value instanceof Number)) {
                    return key + " 应为数字，实际是 " + typeName(value);
                }
                break;
            case "boolean":
                if (!(value instanceof Boolean)) {
                    return key + " 应为布尔，实际是 " + typeName(value);
                }
                break;
            case "array":
                if (!(value instanceof List)) {
                    return key + " 应为数组，实际是 " + typeName(value);
                }
                break;
            case "object":
                if (!(value instanceof Map)) {
                    return key + " 应为对象，实际是 " + typeName(value);
                }
                break;
            default:
                return key + " 类型规格未知：" + spec.type();
        }
        if (spec.enumValues() != null && !spec.enumValues().isEmpty()) {
            String sv = String.valueOf(value);
            if (!spec.enumValues().contains(sv)) {
                return key + " 取值 " + sv + " 不在枚举 " + spec.enumValues() + " 内";
            }
        }
        return null;
    }

    /**
     * 返回结构校验：不符合契约返回违例原因；通过返回 null。
     * 仅校验成功结果（ok）；失败/拒绝结果不参与返回结构校验。
     */
    public static String validateReturn(ReturnShape shape, Object output) {
        if (shape == null) {
            return null;
        }
        if ("object".equals(shape.kind())) {
            if (!(output instanceof Map<?, ?> m)) {
                return "返回应为对象，实际是 " + typeName(output);
            }
            for (String key : shape.requiredKeys()) {
                if (!m.containsKey(key)) {
                    return "返回缺契约字段 " + key;
                }
            }
            return null;
        }
        if ("array".equals(shape.kind())) {
            if (!(output instanceof List<?>)) {
                return "返回应为数组，实际是 " + typeName(output);
            }
            return null;
        }
        return null;
    }

    private static String typeName(Object value) {
        return value == null ? "null" : value.getClass().getSimpleName();
    }

    /**
     * 入参 schema → 标准 JSON Schema 字符串（Task 32：模型网关 tools 通道的
     * parameters 取自工具契约注册表——模型不得自造字段）。
     */
    public static String toJsonSchemaString(InputSchema schema) {
        if (schema == null) {
            return "{\"type\":\"object\"}";
        }
        StringBuilder sb = new StringBuilder();
        sb.append("{\"type\":\"object\"");
        if (schema.required() != null && !schema.required().isEmpty()) {
            sb.append(",\"required\":[");
            for (int i = 0; i < schema.required().size(); i++) {
                if (i > 0) {
                    sb.append(',');
                }
                sb.append('"').append(jsonEscape(schema.required().get(i))).append('"');
            }
            sb.append(']');
        }
        sb.append(",\"properties\":{");
        int idx = 0;
        for (Map.Entry<String, PropertySpec> e : schema.properties().entrySet()) {
            if (idx++ > 0) {
                sb.append(',');
            }
            sb.append('"').append(jsonEscape(e.getKey())).append("\":{");
            PropertySpec p = e.getValue();
            sb.append("\"type\":\"").append(p.type()).append('"');
            if (p.minLength() != null) {
                sb.append(",\"minLength\":").append(p.minLength());
            }
            if (p.maxLength() != null) {
                sb.append(",\"maxLength\":").append(p.maxLength());
            }
            if (p.minimum() != null) {
                sb.append(",\"minimum\":").append(p.minimum());
            }
            if (p.maximum() != null) {
                sb.append(",\"maximum\":").append(p.maximum());
            }
            if (p.enumValues() != null && !p.enumValues().isEmpty()) {
                sb.append(",\"enum\":[");
                for (int i = 0; i < p.enumValues().size(); i++) {
                    if (i > 0) {
                        sb.append(',');
                    }
                    sb.append('"').append(jsonEscape(p.enumValues().get(i))).append('"');
                }
                sb.append(']');
            }
            if (p.pattern() != null) {
                sb.append(",\"pattern\":\"").append(jsonEscape(p.pattern())).append('"');
            }
            sb.append('}');
        }
        sb.append("}}");
        return sb.toString();
    }

    private static String jsonEscape(String s) {
        return s == null ? "" : s.replace("\\", "\\\\").replace("\"", "\\\"");
    }
}