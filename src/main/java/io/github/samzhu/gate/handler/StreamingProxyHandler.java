package io.github.samzhu.gate.handler;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.Map;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;
import org.springframework.web.context.request.async.AsyncRequestNotUsableException;
import org.springframework.web.servlet.function.ServerResponse;

import io.micrometer.tracing.Tracer;
import tools.jackson.databind.ObjectMapper;

import io.github.samzhu.gate.config.AnthropicProperties; // 用於建構子中取得 baseUrl
import io.github.samzhu.gate.model.UsageEventData;
import io.github.samzhu.gate.model.UsageEventData;
import io.github.samzhu.gate.service.UsageEventPublisher;
import io.github.samzhu.gate.util.SseParser;
import io.github.samzhu.gate.util.TokenExtractor;

/**
 * 串流代理處理器
 *
 * <p>處理 Claude API 的 SSE（Server-Sent Events）串流回應，執行以下功能：
 * <ul>
 *   <li>代理請求到 Anthropic API（{@code stream: true}）</li>
 *   <li>透傳 SSE 事件給用戶端（即時回應）</li>
 *   <li>解析 SSE 事件提取 Token 用量：
 *       <ul>
 *         <li>{@code message_start} - 提取 input_tokens、model、message_id</li>
 *         <li>{@code message_delta} - 提取 output_tokens、stop_reason</li>
 *       </ul>
 *   </li>
 *   <li>串流結束後發送 CloudEvents 格式的用量事件</li>
 * </ul>
 *
 * <p>使用 {@link ServerResponse#sse} 建立 SSE 回應，支援長達 10 分鐘的串流。
 *
 * @see NonStreamingProxyHandler
 * @see TokenExtractor
 * @see <a href="https://platform.claude.com/docs/en/build-with-claude/streaming">Claude Streaming</a>
 */
@Component
public class StreamingProxyHandler {

    private static final Logger log = LoggerFactory.getLogger(StreamingProxyHandler.class);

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
    public StreamingProxyHandler(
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
     * 處理串流請求，返回 ServerResponse
     *
     * @param requestBody      請求本文
     * @param apiKey           Anthropic API Key
     * @param subject          用戶識別碼
     * @param keyAlias         金鑰別名
     * @param anthropicHeaders 用戶端的 anthropic-* 標頭，僅轉送首值非空白的欄位
     * @return 成功時逐筆送出 SSE，上游拒絕時以單筆資料事件回傳錯誤本文
     */
    public ServerResponse handleStreaming(String requestBody, String apiKey, String subject,
                                           String keyAlias, Map<String, String> anthropicHeaders) {
        if (apiKey == null) {
            return ServerResponse.status(500)
                .body("{\"type\":\"error\",\"error\":{\"type\":\"api_error\",\"message\":\"No API key available\"}}");
        }

        String traceId = getCurrentTraceId();

        return ServerResponse.sse(sseBuilder -> {
            processStream(sseBuilder, requestBody, apiKey, subject, keyAlias, traceId, anthropicHeaders);
        });
    }

    private void processStream(ServerResponse.SseBuilder sseBuilder, String requestBody, String apiKey,
                               String subject, String keyAlias, String traceId,
                               Map<String, String> anthropicHeaders) {
        TokenExtractor tokenExtractor = new TokenExtractor(objectMapper);
        SseParser sseParser = new SseParser(objectMapper);
        final String[] status = {"success"};
        final String[] anthropicRequestId = {null};
        final int[] upstreamStatus = {0};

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

            // 使用 exchange() 方法來取得 InputStream，這樣可以處理串流回應
            // 使用已配置追蹤的 RestClient，讓上游呼叫沿用入口請求的追蹤識別碼。
            requestSpec.body(requestBody)
                .exchange((request, response) -> {
                    try {
                        // 從回應標頭取得 Anthropic request-id
                        anthropicRequestId[0] = response.getHeaders().getFirst("request-id");
                        HttpStatusCode statusCode = response.getStatusCode();
                        upstreamStatus[0] = statusCode.value();

                        if (!statusCode.is2xxSuccessful()) {
                            try (InputStream errorStream = response.getBody()) {
                                String errorBody = new String(errorStream.readAllBytes(), StandardCharsets.UTF_8);
                            log.warn("Anthropic 上游回傳非成功狀態 status={}, requestIdPresent={}",
                                statusCode.value(), anthropicRequestId[0] != null);
                                sseBuilder.data(errorBody);
                                sseBuilder.complete();
                                status[0] = "error";
                            }
                            return null;
                        }

                        // 處理成功的串流回應
                        processStreamResponse(response.getBody(), sseBuilder, sseParser, tokenExtractor);
                        return null;
                    } catch (AsyncRequestNotUsableException e) {
                        // 用戶端提前斷開連接
                        log.warn("用戶端已中斷串流 type={}", e.getClass().getSimpleName());
                        status[0] = "client_disconnected";
                        return null;
                    } catch (IOException e) {
                        if (isClientDisconnectedException(e)) {
                            log.warn("寫入串流時用戶端已斷線 type={}", e.getClass().getSimpleName());
                            status[0] = "client_disconnected";
                        } else {
                            log.error("串流讀寫失敗 type={}", e.getClass().getSimpleName());
                            status[0] = "error";
                            try {
                                sseBuilder.error(e);
                            } catch (Exception ignored) {}
                        }
                        return null;
                    }
                });
        } catch (Exception e) {
            // 檢查根本原因是否為用戶端斷開
            if (isClientDisconnectedException(e)) {
                log.warn("用戶端已中斷串流 type={}", e.getClass().getSimpleName());
                status[0] = "client_disconnected";
            } else {
                log.error("串流處理失敗 type={}", e.getClass().getSimpleName());
                status[0] = "error";
                try {
                    sseBuilder.error(e);
                } catch (Exception ignored) {}
            }
        } finally {
            if (upstreamStatus[0] != 429) {
                publishUsageEvent(tokenExtractor, status[0], keyAlias, traceId, anthropicRequestId[0], subject);
            }
        }
    }

    /**
     * 逐行讀取 UTF-8 串流，遇到空行便送出事件，不等待上游結束。
     *
     * @throws IOException 讀取上游或寫入用戶端失敗時，由呼叫端判別斷線並結算用量
     */
    private void processStreamResponse(InputStream inputStream, ServerResponse.SseBuilder sseBuilder,
                                        SseParser sseParser, TokenExtractor tokenExtractor) throws IOException {
        try (BufferedReader reader = new BufferedReader(
                new InputStreamReader(inputStream, StandardCharsets.UTF_8))) {

            // 只有串流開頭的 BOM 是編碼標記，事件中的同一字元屬於資料。
            String line = reader.readLine();
            if (line != null && line.startsWith("\uFEFF")) {
                line = line.substring(1);
            }

            String eventType = null;
            StringBuilder data = new StringBuilder();
            for (; line != null; line = reader.readLine()) {
                if (line.isEmpty()) {
                    // 每行都附加換行，因此空的 data 欄位也能和純註解區分。
                    if (!data.isEmpty()) {
                        data.setLength(data.length() - 1);
                        String content = data.toString();
                        tokenExtractor.processEvent(sseParser.parse(content));
                        try { tokenExtractor.processAnthropicUsage(objectMapper.readTree(content)); }
                        catch (Exception ignored) { }
                        if (eventType != null && !eventType.isEmpty()) {
                            sseBuilder.event(eventType);
                        }
                        sseBuilder.data(content);
                        data.setLength(0);
                    }
                    eventType = null;
                    continue;
                }

                String value = sseParser.extractData(line);
                if (value != null) {
                    data.append(value).append('\n');
                } else {
                    String name = sseParser.extractEventType(line);
                    if (name != null) {
                        eventType = name;
                    }
                }
            }

            // 上游未以空行結束的最後一筆事件不完整，不能轉送或計入用量。
            sseBuilder.complete();
        }
    }

    private void publishUsageEvent(TokenExtractor tokenExtractor, String status,
                                    String keyAlias, String traceId,
                                    String anthropicRequestId, String subject) {
        UsageEventData eventData = tokenExtractor.buildUsageEventData(status, keyAlias, traceId, anthropicRequestId, subject);
        usageEventPublisher.publish(eventData);

        // 用量由事件承載，日誌只保留排查轉送問題所需的識別碼與耗時。
        log.info("訊息處理結束 status={}, stream={}, keyAlias={}, traceId={}, latencyMs={}",
            eventData.status(), eventData.stream(), keyAlias, traceId, eventData.latencyMs());

        log.debug("串流處理結束 keyAlias={}, traceId={}, anthropicRequestId={}, messageId={}",
            keyAlias, traceId, anthropicRequestId, tokenExtractor.getMessageId());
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

    /**
     * 檢查異常是否為用戶端斷開連接導致
     * <p>常見情況：
     * <ul>
     *   <li>Broken pipe - 用戶端關閉連接後伺服器嘗試寫入</li>
     *   <li>Connection reset - 用戶端強制重置連接</li>
     *   <li>ClientAbortException - Tomcat 檢測到用戶端中斷</li>
     * </ul>
     *
     * @param e 要檢查的異常
     * @return 如果是用戶端斷開導致的異常則返回 true
     */
    private boolean isClientDisconnectedException(Throwable e) {
        if (e == null) {
            return false;
        }

        // 檢查異常類型
        String className = e.getClass().getName();
        if (className.contains("ClientAbortException") ||
            className.contains("AsyncRequestNotUsableException")) {
            return true;
        }

        // 檢查異常訊息
        String message = e.getMessage();
        if (message != null) {
            String lowerMessage = message.toLowerCase();
            if (lowerMessage.contains("broken pipe") ||
                lowerMessage.contains("connection reset") ||
                lowerMessage.contains("client disconnected")) {
                return true;
            }
        }

        // 遞迴檢查根本原因
        Throwable cause = e.getCause();
        if (cause != null && cause != e) {
            return isClientDisconnectedException(cause);
        }

        return false;
    }
}
