package io.github.samzhu.gate.config;

import java.util.HashMap;
import java.util.Map;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.servlet.function.RouterFunction;
import org.springframework.web.servlet.function.RouterFunctions;
import org.springframework.web.servlet.function.ServerRequest;
import org.springframework.web.servlet.function.ServerResponse;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import io.github.samzhu.gate.handler.NonStreamingProxyHandler;
import io.github.samzhu.gate.handler.OpenAiResponsesHandler;
import io.github.samzhu.gate.handler.SimpleProxyHandler;
import io.github.samzhu.gate.handler.StreamingProxyHandler;
import io.github.samzhu.gate.service.ApiKeyRotationService;
import io.github.samzhu.gate.service.ApiKeySelection;

/**
 * Spring Cloud Gateway Server MVC 路由配置
 *
 * <p>定義 Claude API 代理路由（按註冊順序，更具體的路徑優先）：
 * <ul>
 *   <li>{@code POST /v1/messages/count_tokens} - Token 計算 API</li>
 *   <li>{@code POST /v1/messages} - 訊息 API（支援串流/非串流）</li>
 * </ul>
 *
 * <p>{@code /v1/messages} 處理流程：
 * <ol>
 *   <li>從 JWT 取得用戶識別（subject）</li>
 *   <li>透過 Round Robin 策略選擇 API Key</li>
 *   <li>根據請求中的 {@code stream} 參數分流：
 *       <ul>
 *         <li>{@code stream: true} → 串流處理（SSE）</li>
 *         <li>{@code stream: false} → 非串流處理（JSON）</li>
 *       </ul>
 *   </li>
 *   <li>代理請求到 Anthropic API 並追蹤 Token 用量</li>
 * </ol>
 *
 * @see StreamingProxyHandler
 * @see NonStreamingProxyHandler
 * @see SimpleProxyHandler
 * @see <a href="https://platform.claude.com/docs/en/api/messages/create">Claude Messages API</a>
 * @see <a href="https://platform.claude.com/docs/en/api/messages/count_tokens">Claude Count Tokens API</a>
 */
@Configuration
public class GatewayConfig {

    private static final Logger log = LoggerFactory.getLogger(GatewayConfig.class);
    private static final String ANTHROPIC_HEADER_PREFIX = "anthropic-";

    private final ApiKeyRotationService apiKeyRotationService;
    private final StreamingProxyHandler streamingProxyHandler;
    private final NonStreamingProxyHandler nonStreamingProxyHandler;
    private final SimpleProxyHandler simpleProxyHandler;
    private final ObjectMapper objectMapper;
    private final OpenAiResponsesHandler openAiResponsesHandler;
    private final OpenAiProperties openAiProperties;

    /**
     * 建立訊息路由。三種轉送方式共用同一個金鑰輪替順序。
     *
     * @param apiKeyRotationService 選取本次請求使用的上游金鑰
     * @param streamingProxyHandler 逐筆回傳 SSE 事件
     * @param nonStreamingProxyHandler 轉送完整 JSON 回應
     * @param simpleProxyHandler 處理不發布用量的 Token 計算請求
     * @param objectMapper 只讀取分流欄位，原始請求本文另行轉送
     */
    public GatewayConfig(
            ApiKeyRotationService apiKeyRotationService,
            StreamingProxyHandler streamingProxyHandler,
            NonStreamingProxyHandler nonStreamingProxyHandler,
            SimpleProxyHandler simpleProxyHandler,
            ObjectMapper objectMapper,
            OpenAiResponsesHandler openAiResponsesHandler,
            OpenAiProperties openAiProperties) {
        this.apiKeyRotationService = apiKeyRotationService;
        this.streamingProxyHandler = streamingProxyHandler;
        this.nonStreamingProxyHandler = nonStreamingProxyHandler;
        this.simpleProxyHandler = simpleProxyHandler;
        this.objectMapper = objectMapper;
        this.openAiResponsesHandler = openAiResponsesHandler;
        this.openAiProperties = openAiProperties;
    }

    /**
     * 註冊兩條需要 JWT 的 POST 路由，由 Spring Security 先驗證身分。
     *
     * @return 計算 Token 與建立訊息的路由
     */
    @Bean
    public RouterFunction<ServerResponse> messagesRoute() {
        // 計算 Token 使用獨立處理器，即使本文含有 stream 也不進入訊息串流。
        var builder = RouterFunctions.route()
            .POST("/v1/messages/count_tokens", this::handleCountTokens)
            .POST("/v1/messages", this::handleMessages);
        if (openAiProperties.isConfigured()) {
            builder.POST("/v1/responses", this::handleResponses);
        }
        return builder.build();
    }

    /**
     * 處理需要 Gate Access Token 的 Responses API 請求。
     * @param request 已由 Spring Security 驗證的請求
     * @return 固定 OpenAI 上游的 JSON 或 SSE 回應
     */
    private ServerResponse handleResponses(ServerRequest request) throws Exception {
        String body = request.body(String.class);
        boolean stream;
        try {
            JsonNode root = objectMapper.readTree(body);
            stream = root != null && root.has("stream") && root.get("stream").asBoolean(false);
        } catch (Exception e) {
            return ServerResponse.badRequest().contentType(MediaType.APPLICATION_JSON)
                .body("{\"error\":{\"type\":\"invalid_request_error\"}}");
        }
        return openAiResponsesHandler.handle(body, getSubjectFromRequest(request), stream);
    }

    /**
     * 處理 {@code POST /v1/messages}，依 {@code stream} 選擇處理器。
     *
     * @param request 已驗證的 JSON 請求，只轉送本文和選定的 Anthropic 標頭
     * @return JSON 或 SSE 回應，未設定金鑰時直接回傳 500
     */
    private ServerResponse handleMessages(ServerRequest request) {
        try {
            // 讀取請求本文
            String requestBody = request.body(String.class);

            // 取得 API Key
            ApiKeySelection selection = apiKeyRotationService.getNextApiKey();
            if (selection == null) {
                log.error("沒有可用的上游金鑰");
                return ServerResponse.status(500)
                    .contentType(MediaType.APPLICATION_JSON)
                    .body("{\"type\":\"error\",\"error\":{\"type\":\"api_error\",\"message\":\"No Anthropic API key configured\"}}");
            }

            // 從 JWT 取得 subject
            String subject = getSubjectFromRequest(request);
            String keyAlias = selection.alias();
            String apiKey = selection.key();

            // 提取帶有 anthropic-* 前綴的標頭（用於 Beta 功能、版本控制等）
            Map<String, String> anthropicHeaders = extractAnthropicHeaders(request);

            // 只讀取分流欄位，保留原始本文中的未知欄位、空白與 null。
            boolean isStreaming = isStreamingRequest(requestBody);

            log.debug("轉送訊息 keyAlias={}, streaming={}, anthropicHeaderCount={}",
                keyAlias, isStreaming, anthropicHeaders.size());

            if (isStreaming) {
                // 串流請求 - 使用 ServerResponse.sse()
                return streamingProxyHandler.handleStreaming(
                    requestBody, apiKey, subject, keyAlias, anthropicHeaders);
            } else {
                // 非串流請求 - 返回 JSON 回應
                return nonStreamingProxyHandler.handleNonStreaming(
                    requestBody, apiKey, subject, keyAlias, anthropicHeaders);
            }
        } catch (Exception e) {
            log.error("訊息請求處理失敗 type={}", e.getClass().getSimpleName());
            return ServerResponse.status(500)
                .contentType(MediaType.APPLICATION_JSON)
                .body("{\"type\":\"error\",\"error\":{\"type\":\"api_error\",\"message\":\"" +
                    e.getMessage().replace("\"", "\\\"") + "\"}}");
        }
    }

    /**
     * 處理 /v1/messages/count_tokens 請求
     *
     * <p>只轉送原始請求本文與選定的 Anthropic 標頭，不發布用量事件。
     *
     * @param request 已驗證的 Token 計算請求
     * @return 上游 JSON 回應，未設定金鑰時直接回傳 500
     */
    private ServerResponse handleCountTokens(ServerRequest request) {
        try {
            String requestBody = request.body(String.class);

            ApiKeySelection selection = apiKeyRotationService.getNextApiKey();
            if (selection == null) {
                log.error("無法計算 Token，尚未設定上游金鑰");
                return ServerResponse.status(500)
                    .contentType(MediaType.APPLICATION_JSON)
                    .body("{\"type\":\"error\",\"error\":{\"type\":\"api_error\",\"message\":\"No Anthropic API key configured\"}}");
            }

            // 提取帶有 anthropic-* 前綴的標頭
            Map<String, String> anthropicHeaders = extractAnthropicHeaders(request);

            log.debug("轉送 Token 計算請求 keyAlias={}, anthropicHeaderCount={}",
                selection.alias(), anthropicHeaders.size());

            return simpleProxyHandler.proxyRequest(
                "/v1/messages/count_tokens",
                requestBody,
                selection.key(),
                selection.alias(),
                anthropicHeaders
            );
        } catch (Exception e) {
            log.error("Token 計算請求處理失敗 type={}", e.getClass().getSimpleName());
            return ServerResponse.status(500)
                .contentType(MediaType.APPLICATION_JSON)
                .body("{\"type\":\"error\",\"error\":{\"type\":\"api_error\",\"message\":\"" +
                    e.getMessage().replace("\"", "\\\"") + "\"}}");
        }
    }

    /**
     * 從請求中取得 JWT subject
     */
    private String getSubjectFromRequest(ServerRequest request) {
        try {
            var principal = request.principal();
            if (principal.isPresent()) {
                Object p = principal.get();
                if (p instanceof org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken jwtAuth) {
                    Jwt jwt = jwtAuth.getToken();
                    return jwt.getSubject();
                }
            }
        } catch (Exception e) {
            log.debug("無法從 JWT 取得使用者識別碼 type={}", e.getClass().getSimpleName());
        }
        return "anonymous";
    }

    /**
     * 使用 Jackson 的布林轉換判斷串流模式。欄位缺漏或解析失敗時走 JSON 路徑。
     */
    private boolean isStreamingRequest(String requestBody) {
        try {
            JsonNode root = objectMapper.readTree(requestBody);
            if (root.has("stream")) {
                return root.get("stream").asBoolean(false);
            }
        } catch (Exception e) {
            log.warn("無法判斷串流模式，改以 JSON 轉送 type={}", e.getClass().getSimpleName());
        }
        return false;
    }

    /**
     * 從請求中提取帶有 anthropic-* 前綴的標頭
     *
     * <p>透明轉發所有 Anthropic 相關標頭，支援：
     * <ul>
     *   <li>{@code anthropic-version} - API 版本</li>
     *   <li>{@code anthropic-beta} - Beta 功能（如 context_management）</li>
     *   <li>其他未來可能新增的 anthropic-* headers</li>
     * </ul>
     *
     * @see <a href="https://platform.claude.com/docs/en/build-with-claude/context-editing">Context Editing</a>
     */
    private Map<String, String> extractAnthropicHeaders(ServerRequest request) {
        Map<String, String> anthropicHeaders = new HashMap<>();
        HttpHeaders headers = request.headers().asHttpHeaders();

        for (String headerName : headers.headerNames()) {
            if (headerName.toLowerCase().startsWith(ANTHROPIC_HEADER_PREFIX)) {
                String value = headers.getFirst(headerName);
                if (value != null && !value.isBlank()) {
                    anthropicHeaders.put(headerName.toLowerCase(), value);
                }
            }
        }

        return anthropicHeaders;
    }
}
