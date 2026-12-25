package io.hospital.eqparts.shell;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Properties;

/**
 * 配置加载（Task 12）：{@code config/application.properties} 作为缺省值，
 * **环境变量优先覆盖** —— 凭据以环境变量为准，配置文件只是键位模板/缺省参考。
 *
 * <p>本类不读任何真实密钥进日志；toString 风格输出一律掩码。
 */
public final class ConfigLoader {

    private ConfigLoader() {
    }

    /** 合并后的有效配置：properties 缺省 + 环境变量覆盖。 */
    public static Map<String, String> effectiveEnv(Path propertiesFile) {
        Map<String, String> merged = new LinkedHashMap<>();
        merged.putAll(fromProperties(propertiesFile));
        merged.putAll(System.getenv());
        return merged;
    }

    public static Map<String, String> fromProperties(Path propertiesFile) {
        Map<String, String> values = new LinkedHashMap<>();
        if (propertiesFile == null || !Files.exists(propertiesFile)) {
            return values;
        }
        Properties props = new Properties();
        try (InputStream in = Files.newInputStream(propertiesFile)) {
            props.load(in);
        } catch (IOException e) {
            // 配置模板读不了不致命：环境变量仍可用。
            return values;
        }
        for (String name : props.stringPropertyNames()) {
            String value = props.getProperty(name);
            if (value != null && !value.isBlank()) {
                values.put(name, value.trim());
            }
        }
        return values;
    }
}