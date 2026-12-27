package io.github.samzhu.gate.handler;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Instant;

import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.util.MultiValueMap;
import org.springframework.web.servlet.ModelAndView;
import org.springframework.web.servlet.function.ServerResponse;

import jakarta.servlet.ServletException;
import jakarta.servlet.http.Cookie;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

import io.micrometer.tracing.Tracer;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import io.github.samzhu.gate.config.OpenAiProperties;
import io.github.samzhu.gate.model.UsageEventData;
import io.github.samzhu.gate.service.UsageEventPublisher;
import io.github.samzhu.gate.util.ProviderUsageMapper;

/** 固定轉送 OpenAI Responses API，並發布共用用量事件。 */
@Component
public class OpenAiResponsesHandler {
    private final OpenAiProperties properties;
    private final HttpClient client;
    private final ObjectMapper mapper;
    private final UsageEventPublisher publisher;
    private final Tracer tracer;

    /** 建立不跟隨重新導向的 OpenAI client。
     * @param properties OpenAI 伺服器端 key 與固定 origin
     * @param mapper JSON mapper
     * @param publisher usage event publisher
     * @param tracer Gate trace provider
     */
    public OpenAiResponsesHandler(OpenAiProperties properties, ObjectMapper mapper,
            UsageEventPublisher publisher, Tracer tracer) {
        this.properties = properties;
        this.client = HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NEVER).build();
        this.mapper = mapper;
        this.publisher = publisher;
        this.tracer = tracer;
    }

    /**
     * 將請求送至固定 Responses 路徑。
     * @param body 原始 JSON request body
     * @param userId 已驗證 JWT subject
     * @param stream 是否使用 SSE
     * @return 保留上游狀態的 JSON 或 SSE response
     */
    public ServerResponse handle(String body, String userId, boolean stream) {
        if (!properties.isConfigured()) return ServerResponse.notFound().build();
        long start = System.currentTimeMillis();
        String traceId = traceId();
        try {
            HttpRequest request = HttpRequest.newBuilder(URI.create(properties.baseUrl()).resolve("/v1/responses"))
                .header("Content-Type", "application/json")
                .header("Accept", stream ? "text/event-stream" : "application/json")
                .header("Authorization", "Bearer " + properties.apiKey())
                .POST(HttpRequest.BodyPublishers.ofString(body, StandardCharsets.UTF_8))
                .build();
            HttpResponse<InputStream> response = client.send(request, HttpResponse.BodyHandlers.ofInputStream());
            String requestId = response.headers().firstValue("x-request-id").orElse(null);
            String retryAfter = response.headers().firstValue("retry-after").orElse(null);
            String contentType = response.headers().firstValue("content-type").orElse(
                stream ? MediaType.TEXT_EVENT_STREAM_VALUE : MediaType.APPLICATION_JSON_VALUE);
            if (response.statusCode() < 200 || response.statusCode() >= 300) {
                String errorBody;
                try (InputStream input = response.body()) {
                    errorBody = new String(input.readAllBytes(), StandardCharsets.UTF_8);
                }
                if (response.statusCode() != 429) {
                    publishError(errorBody, userId, stream, "error", start, traceId, requestId);
                } else {
                    org.slf4j.LoggerFactory.getLogger(OpenAiResponsesHandler.class)
                        .warn("OpenAI 上游回傳 429，略過用量事件 requestIdPresent={}", requestId != null);
                }
                var headers = new HttpHeaders();
                headers.set(HttpHeaders.CONTENT_TYPE, contentType);
                if (retryAfter != null) headers.set(HttpHeaders.RETRY_AFTER, retryAfter);
                if (requestId != null) headers.set("x-request-id", requestId);
                return ServerResponse.status(response.statusCode()).headers(h -> h.addAll(headers)).body(errorBody);
            }
            if (!stream) {
                String responseBody;
                try (InputStream input = response.body()) {
                    responseBody = new String(input.readAllBytes(), StandardCharsets.UTF_8);
                }
                publishJson(responseBody, userId, false, "success", start, traceId, requestId);
                var headers = new HttpHeaders();
                headers.set(HttpHeaders.CONTENT_TYPE, contentType);
                if (requestId != null) headers.set("x-request-id", requestId);
                return ServerResponse.status(response.statusCode()).headers(h -> h.addAll(headers)).body(responseBody);
            }
            InputStream input = response.body();
            ServerResponse sseResponse = ServerResponse.sse(
                sse -> forwardSse(input, sse, userId, start, traceId, requestId));
            return withRequestId(sseResponse, requestId);
        } catch (Exception e) {
            publish(new UsageEventData(userId, Instant.now(), null, stream, "error",
                System.currentTimeMillis() - start, traceId, properties.keyAlias(), "gateway_error", null,
                "openai", null, null, null, null, null, null, null, null));
            return ServerResponse.status(502).contentType(MediaType.APPLICATION_JSON)
                .body("{\"error\":{\"type\":\"api_error\",\"message\":\"OpenAI upstream request failed\"}}");
        }
    }

    private void forwardSse(InputStream input, ServerResponse.SseBuilder sse, String userId,
            long start, String traceId, String requestId) {
        boolean published = false;
        String status = "upstream_disconnected";
        UsageEventData observed = null;
        try (var reader = new BufferedReader(new InputStreamReader(input, StandardCharsets.UTF_8))) {
            String eventName = null;
            StringBuilder data = new StringBuilder();
            String line;
            while ((line = reader.readLine()) != null) {
                if (line.isEmpty()) {
                    if (!data.isEmpty()) {
                        String payload = data.substring(0, data.length() - 1);
                        JsonNode event = parse(payload);
                        String type = eventName != null ? eventName : text(event, "type");
                        if (type != null) sse.event(type);
                        sse.data(payload);
                        JsonNode response = event != null && event.has("response") ? event.get("response") : event;
                        if (response != null && response.has("usage")) {
                            observed = mapOpenAi(response, userId, true, "incomplete", start, traceId, requestId);
                        }
                        if ("response.completed".equals(type)) {
                            observed = mapOpenAi(response, userId, true, "success", start, traceId, requestId);
                            publish(observed);
                            published = true;
                            status = "success";
                        } else if ("response.failed".equals(type)) {
                            observed = mapOpenAi(response, userId, true, "error", start, traceId, requestId);
                            status = "error";
                        } else if ("response.incomplete".equals(type)) {
                            observed = mapOpenAi(response, userId, true, "incomplete", start, traceId, requestId);
                            status = "incomplete";
                        }
                        data.setLength(0);
                    }
                    eventName = null;
                } else if (line.startsWith("event:")) {
                    eventName = line.substring(6).stripLeading();
                } else if (line.startsWith("data:")) {
                    data.append(line.substring(5).stripLeading()).append('\n');
                }
            }
            sse.complete();
        } catch (Exception e) {
            status = "client_disconnected";
        } finally {
            if (!published) {
                publish(observed == null
                    ? new UsageEventData(userId, Instant.now(), null, true, status,
                        System.currentTimeMillis() - start, traceId, properties.keyAlias(), null, null,
                        "openai", null, requestId, null, null, null, null, null, null)
                    : withStatus(observed, status, System.currentTimeMillis() - start));
            }
        }
    }

    private ServerResponse withRequestId(ServerResponse response, String requestId) {
        if (requestId == null) return response;
        HttpHeaders headers = new HttpHeaders();
        headers.putAll(response.headers());
        headers.set("x-request-id", requestId);
        HttpHeaders readonlyHeaders = HttpHeaders.readOnlyHttpHeaders(headers);
        return new ServerResponse() {
            @Override
            public org.springframework.http.HttpStatusCode statusCode() {
                return response.statusCode();
            }

            @Override
            public HttpHeaders headers() {
                return readonlyHeaders;
            }

            @Override
            public MultiValueMap<String, Cookie> cookies() {
                return response.cookies();
            }

            @Override
            public ModelAndView writeTo(HttpServletRequest request, HttpServletResponse servletResponse,
                    ServerResponse.Context context) throws ServletException, IOException {
                servletResponse.setHeader("x-request-id", requestId);
                return response.writeTo(request, servletResponse, context);
            }
        };
    }

    private UsageEventData mapOpenAi(JsonNode response, String userId, boolean stream, String status,
            long start, String traceId, String requestId) {
        return ProviderUsageMapper.openai(response, userId, stream, status,
            System.currentTimeMillis() - start, traceId, properties.keyAlias(), requestId, mapper);
    }

    private UsageEventData withStatus(UsageEventData event, String status, long latency) {
        return new UsageEventData(event.userId(), event.eventTime(), event.model(), event.stream(), status,
            latency, event.traceId(), event.keyAlias(), event.errorType(), event.stopReason(), event.provider(),
            event.responseId(), event.requestId(), event.inputTokens(), event.outputTokens(),
            event.cacheReadTokens(), event.cacheCreationTokens(), event.reasoningTokens(), event.rawUsage());
    }

    private void publishJson(String json, String userId, boolean stream, String status,
            long start, String traceId, String requestId) {
        JsonNode root = parse(json);
        publish(root == null ? new UsageEventData(userId, Instant.now(), null, stream, status,
            System.currentTimeMillis() - start, traceId, properties.keyAlias(), null, null,
            "openai", null, requestId, null, null, null, null, null, null)
            : mapOpenAi(root, userId, stream, status, start, traceId, requestId));
    }

    private void publishError(String json, String userId, boolean stream, String status,
            long start, String traceId, String requestId) {
        publishJson(json, userId, stream, status, start, traceId, requestId);
    }

    private void publish(UsageEventData event) { publisher.publish(event); }
    private JsonNode parse(String json) {
        try { return mapper.readTree(json); } catch (Exception e) { return null; }
    }
    private String text(JsonNode node, String key) {
        return node == null || !node.has(key) || node.get(key).isNull() ? null : node.get(key).asString();
    }
    private String traceId() {
        var span = tracer.currentSpan();
        return span == null ? null : span.context().traceId();
    }
}
