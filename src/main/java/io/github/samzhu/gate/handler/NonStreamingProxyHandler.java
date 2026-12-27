package io.github.samzhu.gate.handler;

import java.time.Instant;
import java.util.Map;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;
import org.springframework.web.servlet.function.ServerResponse;

import io.micrometer.tracing.Tracer;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import io.github.samzhu.gate.config.AnthropicProperties;
import io.github.samzhu.gate.model.UsageEventData;
import io.github.samzhu.gate.service.UsageEventPublisher;
import io.github.samzhu.gate.util.ProviderUsageMapper;

/**
 * 非串流代理處理器
 *
 * <p>處理 Claude API 的非串流 JSON 回應（{@code stream: false}），執行以下功能：
 * <ul>
 *   <li>代理請求到 Anthropic API</li>
 *   <li>解析完整 JSON 回應提取 Token 用量：
 *       <ul>
 *         <li>{@code usage.input_tokens} - 輸入 Token 數</li>
 *         <li>{@code usage.output_tokens} - 輸出 Token 數</li>
 *         <li>{@code usage.cache_creation_input_tokens} - 快取建立 Token</li>
 *         <li>{@code usage.cache_read_input_tokens} - 快取讀取 Token</li>
 *       </ul>
 *   </li>
 *   <li>發送 CloudEvents 格式的用量事件到 Pub/Sub</li>
 * </ul>
 *
 * <p>注意：Claude Code CLI 主要使用串流模式，非串流模式較少使用。
 *
 * @see StreamingProxyHandler
 * @see <a href="https://platform.claude.com/docs/en/api/messages/create">Claude Messages API</a>
 */
@Component
public class NonStreamingProxyHandler {

    private static final Logger log = LoggerFactory.getLogger(NonStreamingProxyHandler.class);

    private final UsageEventPublisher usageEventPublisher;
    private final ObjectMapper objectMapper;
    private final RestClient restClient;
    private final Tracer tracer;

    /**
     * 使用 Spring 提供的 HTTP 用戶端建立器，讓上游呼叫沿用目前的追蹤資訊。
     *
     * @param anthropicProperties Anthropic API 配置
     * @param usageEventPublisher 用量事件發布器
     * @param objectMapper JSON 物件映射器
     * @param restClientBuilder Spring 自動配置的 RestClient.Builder（已包含 追蹤功能）
     * @param tracer Micrometer Tracer
     * @see <a href="https://docs.spring.io/spring-boot/reference/actuator/tracing.html">Spring Boot Tracing</a>
     */
    public NonStreamingProxyHandler(
            AnthropicProperties anthropicProperties,
            UsageEventPublisher usageEventPublisher,
            ObjectMapper objectMapper,
            RestClient.Builder restClientBuilder,
            Tracer tracer) {
        this.usageEventPublisher = usageEventPublisher;
        this.objectMapper = objectMapper;
        this.tracer = tracer;
        // 使用 Spring 自動配置的 Builder，確保 Tracing 自動傳播
        this.restClient = restClientBuilder
            .baseUrl(anthropicProperties.baseUrl())
            .build();
    }

    /**
     * 處理非串流請求
     *
     * @param requestBody      請求本文
     * @param apiKey           Anthropic API Key
     * @param subject          用戶識別碼
     * @param keyAlias         金鑰別名
     * @param anthropicHeaders 用戶端的 anthropic-* 標頭，僅轉送首值非空白的欄位
     * @return 上游狀態碼及 JSON 本文，轉送失敗時回傳 502
     */
    public ServerResponse handleNonStreaming(String requestBody, String apiKey, String subject,
                                              String keyAlias, Map<String, String> anthropicHeaders) {
        long startTime = System.currentTimeMillis();
        String traceId = getCurrentTraceId();

        try {
            // 建立 RestClient 請求
            RestClient.RequestBodySpec requestSpec = restClient.post()
                .uri("/v1/messages")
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

            // 使用 exchange() 方法來取得完整的回應資訊
            // 使用已配置追蹤的 RestClient，讓上游呼叫沿用入口請求的追蹤識別碼。
            return requestSpec.body(requestBody)
                .exchange((request, response) -> {
                    String responseBody = new String(response.getBody().readAllBytes());
                    HttpStatusCode statusCode = response.getStatusCode();

                    // 從回應標頭取得 Anthropic request-id
                    String anthropicRequestId = response.getHeaders().getFirst("request-id");

                    String status = "success";
                    if (!statusCode.is2xxSuccessful()) {
                        log.warn("Anthropic 上游回傳非成功狀態 status={}, requestIdPresent={}",
                            statusCode.value(), anthropicRequestId != null);
                        status = "error";
                    }

                    // 解析回應並提取用量資訊
                    UsageEventData eventData;
                    try {
                        eventData = ProviderUsageMapper.anthropic(objectMapper.readTree(responseBody), subject,
                            false, status, System.currentTimeMillis() - startTime, traceId, keyAlias,
                            anthropicRequestId, objectMapper);
                    } catch (Exception parseFailure) {
                        eventData = emptyEvent(subject, false, status, startTime, keyAlias, traceId, anthropicRequestId);
                    }
                    if (statusCode.value() != 429) {
                        usageEventPublisher.publish(eventData);
                    }

                    // 用量由事件承載，日誌只保留排查轉送問題所需的識別碼與耗時。
                    log.info("訊息處理結束 status={}, stream={}, keyAlias={}, traceId={}, latencyMs={}",
                        eventData.status(), eventData.stream(), keyAlias, traceId, eventData.latencyMs());

                    log.debug("非串流處理結束 keyAlias={}, traceId={}, requestId={}, responseId={}",
                        keyAlias, traceId, anthropicRequestId, eventData.responseId());

                    return ServerResponse.status(HttpStatus.valueOf(statusCode.value()))
                        .contentType(MediaType.APPLICATION_JSON)
                        .body(responseBody);
                });

        } catch (Exception e) {
            log.error("非串流請求轉送失敗 type={}", e.getClass().getSimpleName());
            return buildErrorResponse(e.getMessage(), startTime, keyAlias, traceId, subject);
        }
    }

    /**
     * 從回應中解析用量資訊
     */
    private UsageEventData emptyEvent(String userId, boolean stream, String status, long startTime,
            String keyAlias, String traceId, String requestId) {
        return new UsageEventData(userId, Instant.now(), null, stream, status,
            System.currentTimeMillis() - startTime, traceId, keyAlias, null, null,
            "anthropic", null, requestId, null, null, null, null, null, null);
    }

    /**
     * 為轉送失敗發布一筆錯誤事件，再回傳 HTTP 502 與相容的 JSON 錯誤格式。
     */
    private ServerResponse buildErrorResponse(String message, long startTime,
                                               String keyAlias, String traceId,
                                               String subject) {
        // 發送錯誤用量事件
        UsageEventData eventData = new UsageEventData(subject, Instant.now(), null, false, "error",
            System.currentTimeMillis() - startTime, traceId, keyAlias, "gateway_error", null,
            "anthropic", null, null, null, null, null, null, null, null);

        usageEventPublisher.publish(eventData);

        String errorBody = String.format(
            "{\"type\":\"error\",\"error\":{\"type\":\"api_error\",\"message\":\"%s\"}}",
            message.replace("\"", "\\\"")
        );

        return ServerResponse.status(HttpStatus.BAD_GATEWAY)
            .contentType(MediaType.APPLICATION_JSON)
            .body(errorBody);
    }

    /**
     * 取得當前 OpenTelemetry Trace ID
     */
    private String getCurrentTraceId() {
        try {
            var currentSpan = tracer.currentSpan();
            if (currentSpan != null && currentSpan.context() != null) {
                return currentSpan.context().traceId();
            }
        } catch (Exception e) {
            log.debug("無法取得追蹤識別碼 type={}", e.getClass().getSimpleName());
        }
        return null;
    }
}
