package io.github.samzhu.gate.handler;

import java.util.Map;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;
import org.springframework.web.servlet.function.ServerResponse;

import io.github.samzhu.gate.config.AnthropicProperties;

/**
 * 簡單代理處理器
 *
 * <p>處理不需要追蹤 Token 用量的 Claude API 請求，例如：
 * <ul>
 *   <li>{@code POST /v1/messages/count_tokens} - Token 計算</li>
 * </ul>
 *
 * <p>此處理器直接轉發請求到 Anthropic API，不進行用量追蹤。
 *
 * @see NonStreamingProxyHandler
 * @see <a href="https://platform.claude.com/docs/en/api/messages/count_tokens">Claude Count Tokens API</a>
 */
@Component
public class SimpleProxyHandler {

    private static final Logger log = LoggerFactory.getLogger(SimpleProxyHandler.class);

    private final RestClient restClient;

    /**
     * 使用 Spring 提供的 HTTP 用戶端建立器，讓上游呼叫沿用目前的追蹤資訊。
     *
     * @param anthropicProperties Anthropic API 配置
     * @param restClientBuilder Spring 自動配置的 RestClient.Builder（已包含 追蹤功能）
     * @see <a href="https://docs.spring.io/spring-boot/reference/actuator/tracing.html">Spring Boot Tracing</a>
     */
    public SimpleProxyHandler(AnthropicProperties anthropicProperties, RestClient.Builder restClientBuilder) {
        // 使用 Spring 自動配置的 Builder，確保 Tracing 自動傳播
        this.restClient = restClientBuilder
            .baseUrl(anthropicProperties.baseUrl())
            .build();
    }

    /**
     * 代理請求到指定的 Anthropic API 端點
     *
     * @param path             API 路徑（例如 /v1/messages/count_tokens）
     * @param requestBody      請求本文
     * @param apiKey           Anthropic API Key
     * @param keyAlias         金鑰別名（用於日誌）
     * @param anthropicHeaders 用戶端的 anthropic-* 標頭，僅轉送首值非空白的欄位
     * @return 上游狀態碼及 JSON 本文，轉送失敗時回傳 502
     */
    public ServerResponse proxyRequest(String path, String requestBody, String apiKey,
                                        String keyAlias, Map<String, String> anthropicHeaders) {
        long startTime = System.currentTimeMillis();

        try {
            // 建立 RestClient 請求
            RestClient.RequestBodySpec requestSpec = restClient.post()
                .uri(path)
                .contentType(MediaType.APPLICATION_JSON)
                .header("x-api-key", apiKey);

            // 設定預設 anthropic-version（如果用戶端沒有提供）
            if (!anthropicHeaders.containsKey("anthropic-version")) {
                requestSpec.header("anthropic-version", "2023-06-01");
            }

            // 透明轉發帶有 anthropic-* 前綴的標頭
            for (Map.Entry<String, String> entry : anthropicHeaders.entrySet()) {
                requestSpec.header(entry.getKey(), entry.getValue());
            }

            log.debug("開始轉送請求 path={}, keyAlias={}", path, keyAlias);

            // 使用 exchange() 方法來取得完整的回應資訊
            // 使用已配置追蹤的 RestClient，讓上游呼叫沿用入口請求的追蹤識別碼。
            return requestSpec.body(requestBody)
                .exchange((request, response) -> {
                    String responseBody = new String(response.getBody().readAllBytes());
                    HttpStatusCode statusCode = response.getStatusCode();
                    long latencyMs = System.currentTimeMillis() - startTime;

                    String anthropicRequestId = response.getHeaders().getFirst("request-id");

                    if (!statusCode.is2xxSuccessful()) {
                        if (statusCode.value() == 429) {
                            log.warn("Anthropic 上游回傳 429，略過用量事件 path={}, latencyMs={}", path, latencyMs);
                        } else {
                            log.warn("Anthropic 上游回傳非成功狀態 path={}, status={}, requestIdPresent={}, latencyMs={}",
                                path, statusCode.value(), anthropicRequestId != null, latencyMs);
                        }
                    } else {
                        log.debug("請求轉送完成 path={}, keyAlias={}, anthropicRequestId={}, latencyMs={}",
                            path, keyAlias, anthropicRequestId, latencyMs);
                    }

                    return ServerResponse.status(HttpStatus.valueOf(statusCode.value()))
                        .contentType(MediaType.APPLICATION_JSON)
                        .body(responseBody);
                });

        } catch (Exception e) {
            log.error("請求轉送失敗 path={}, type={}", path, e.getClass().getSimpleName());
            return buildErrorResponse(e.getMessage());
        }
    }

    /**
     * 將上游連線或讀取失敗轉成 HTTP 502，計算 Token 的請求不發布用量。
     */
    private ServerResponse buildErrorResponse(String message) {
        String errorBody = String.format(
            "{\"type\":\"error\",\"error\":{\"type\":\"api_error\",\"message\":\"%s\"}}",
            message.replace("\"", "\\\"")
        );

        return ServerResponse.status(HttpStatus.BAD_GATEWAY)
            .contentType(MediaType.APPLICATION_JSON)
            .body(errorBody);
    }
}
