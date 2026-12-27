package io.github.samzhu.gate.config;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * OpenAI Responses 上游的獨立憑證設定。
 *
 * @param apiKey OpenAI API Key，僅由 Gate 轉送時使用
 * @param keyAlias 事件中使用的金鑰別名
 */
@ConfigurationProperties(prefix = "openai.api")
public record OpenAiProperties(String apiKey, String keyAlias, String baseUrl) {
    /** 將未設定別名轉成穩定的預設名稱。 */
    public OpenAiProperties {
        keyAlias = keyAlias == null || keyAlias.isBlank() ? "openai-primary" : keyAlias;
        baseUrl = baseUrl == null || baseUrl.isBlank() ? "https://api.openai.com" : baseUrl;
    }

    /** {@return 是否已設定 OpenAI API Key} */
    public boolean isConfigured() {
        return apiKey != null && !apiKey.isBlank();
    }
}
