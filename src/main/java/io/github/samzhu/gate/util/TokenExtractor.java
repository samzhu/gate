package io.github.samzhu.gate.util;

import java.time.Instant;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import io.github.samzhu.gate.model.StreamEvent;
import io.github.samzhu.gate.model.UsageEventData;

/**
 * SSE 串流 Token 用量提取工具
 *
 * <p>從 Claude API 串流事件中累計提取 Token 用量資訊，用於建立用量事件。
 *
 * <p>提取邏輯：
 * <ul>
 *   <li>{@code message_start} 事件 - 提取 input_tokens、cache tokens、model、message_id</li>
 *   <li>{@code message_delta} 事件 - 提取最終 output_tokens、stop_reason</li>
 * </ul>
 *
 * <p>執行緒安全：使用 {@link java.util.concurrent.atomic.AtomicInteger} 和
 * {@link java.util.concurrent.atomic.AtomicReference} 確保並發存取安全，
 * 但通常每個串流請求會獨立使用一個實例。
 *
 * <p>使用方式：
 * <pre>{@code
 * TokenExtractor extractor = new TokenExtractor();
 * // 處理每個 SSE 事件
 * streamEvents.forEach(extractor::processEvent);
 * // 串流結束後建立用量資料
 * UsageEventData data = extractor.buildUsageEventData("success", keyAlias, traceId, requestId, subject);
 * }</pre>
 *
 * @see io.github.samzhu.gate.model.StreamEvent
 * @see io.github.samzhu.gate.model.UsageEventData
 * @see io.github.samzhu.gate.handler.StreamingProxyHandler
 */
public class TokenExtractor {

    private final AtomicInteger inputTokens = new AtomicInteger(0);
    private final AtomicInteger outputTokens = new AtomicInteger(0);
    private final AtomicInteger cacheCreationTokens = new AtomicInteger(0);
    private final AtomicInteger cacheReadTokens = new AtomicInteger(0);
    private final AtomicReference<String> model = new AtomicReference<>();
    private final AtomicReference<String> messageId = new AtomicReference<>();
    private final AtomicReference<String> stopReason = new AtomicReference<>();
    private final AtomicReference<JsonNode> anthropicMessageStartUsage = new AtomicReference<>();
    private final AtomicReference<JsonNode> anthropicMessageDeltaUsage = new AtomicReference<>();
    private final AtomicReference<Integer> usageInputTokens = new AtomicReference<>();
    private final AtomicReference<Integer> usageOutputTokens = new AtomicReference<>();
    private final AtomicReference<Integer> usageCacheCreationTokens = new AtomicReference<>();
    private final AtomicReference<Integer> usageCacheReadTokens = new AtomicReference<>();
    private final long startTime;
    private final ObjectMapper objectMapper;

    /**
     * 為一筆串流請求建立獨立的統計狀態，並開始計算耗時。
     */
    public TokenExtractor() {
        this(new ObjectMapper());
    }

    /** Create one stream usage accumulator with the application mapper. */
    public TokenExtractor(ObjectMapper objectMapper) {
        this.objectMapper = objectMapper;
        this.startTime = System.currentTimeMillis();
    }

    /**
     * 處理串流事件，提取 Token 用量
     *
     * @param event 串流事件
     */
    public void processEvent(StreamEvent event) {
        if (event == null) {
            return;
        }

        if (event.isMessageStart()) {
            // 從 message_start 提取 input_tokens, model, message_id
            inputTokens.set(event.getInputTokens());
            cacheCreationTokens.set(event.getCacheCreationTokens());
            cacheReadTokens.set(event.getCacheReadTokens());
            String eventModel = event.getModel();
            if (eventModel != null) {
                model.set(eventModel);
            }
            String eventMessageId = event.getMessageId();
            if (eventMessageId != null) {
                messageId.set(eventMessageId);
            }
        } else if (event.isMessageDelta()) {
            // 從 message_delta 提取最終 output_tokens 和 stop_reason
            int tokens = event.getOutputTokens();
            if (tokens > 0) {
                outputTokens.set(tokens);
            }
            String eventStopReason = event.getStopReason();
            if (eventStopReason != null) {
                stopReason.set(eventStopReason);
            }
        }
    }

    /** Store only the provider usage object for usage event; this excludes content and metadata. */
    public void processAnthropicUsage(JsonNode root) {
        if (root == null) return;
        String type = root.has("type") ? root.get("type").asString() : null;
        JsonNode usage = "message_start".equals(type) && root.has("message")
            ? root.get("message").get("usage") : root.get("usage");
        if (usage == null || usage.isNull()) return;
        JsonNode safeUsage = UsageDataSanitizer.sanitize(usage, objectMapper);
        if (safeUsage == null) return;
        if ("message_start".equals(type)) {
            anthropicMessageStartUsage.set(safeUsage);
            usageInputTokens.set(integer(usage, "input_tokens"));
            usageCacheCreationTokens.set(integer(usage, "cache_creation_input_tokens"));
            usageCacheReadTokens.set(integer(usage, "cache_read_input_tokens"));
        } else if ("message_delta".equals(type)) {
            anthropicMessageDeltaUsage.set(safeUsage);
            usageOutputTokens.set(integer(usage, "output_tokens"));
        }
    }

    /** Build the isolated Anthropic raw usage object from observed cumulative snapshots. */
    public JsonNode rawAnthropicUsage(ObjectMapper mapper) {
        var raw = mapper.createObjectNode();
        if (anthropicMessageStartUsage.get() != null) raw.set("message_start", anthropicMessageStartUsage.get());
        if (anthropicMessageDeltaUsage.get() != null) raw.set("message_delta", anthropicMessageDeltaUsage.get());
        return raw.size() == 0 ? null : raw;
    }

    /** {@return the last usage count observed in the provider usage snapshots} */
    public Integer getUsageInputTokens() { return usageInputTokens.get(); }
    /** {@return the final cumulative usage output count, or null if absent} */
    public Integer getUsageOutputTokens() { return usageOutputTokens.get(); }
    /** {@return the usage cache creation count, or null if absent} */
    public Integer getUsageCacheCreationTokens() { return usageCacheCreationTokens.get(); }
    /** {@return the usage cache read count, or null if absent} */
    public Integer getUsageCacheReadTokens() { return usageCacheReadTokens.get(); }

    private Integer integer(JsonNode node, String key) {
        JsonNode value = node.get(key);
        return value == null || value.isNull() || !value.isIntegralNumber()
                || !value.canConvertToInt() || value.asInt() < 0 ? null : value.asInt();
    }

    /**
     * 建立用量事件資料
     *
     * @param status 請求狀態 (success/error/client_disconnected)
     * @param keyAlias 金鑰別名
     * @param traceId OpenTelemetry Trace ID
     * @param anthropicRequestId Anthropic 回應的 request-id header
     * @param userId 用戶識別碼（來自 JWT sub claim）
     * @return 用量事件資料
     */
    public UsageEventData buildUsageEventData(String status, String keyAlias, String traceId,
                                               String anthropicRequestId, String userId) {
        Integer input = usageInputTokens.get() != null && usageCacheCreationTokens.get() != null
                && usageCacheReadTokens.get() != null
            ? usageInputTokens.get() + usageCacheCreationTokens.get() + usageCacheReadTokens.get() : null;
        return new UsageEventData(userId, Instant.now(), model.get(), true, status,
            System.currentTimeMillis() - startTime, traceId, keyAlias, null, stopReason.get(),
            "anthropic", messageId.get(), anthropicRequestId, input, usageOutputTokens.get(),
            usageCacheReadTokens.get(), usageCacheCreationTokens.get(), null, rawAnthropicUsage(objectMapper));
    }

    /**
     * 建立用量事件資料 (簡化版，向下相容)
     *
     * @param status 請求狀態 (success/error)
     * @return 用量事件資料
     */
    public UsageEventData buildUsageEventData(String status) {
        return buildUsageEventData(status, null, null, null, null);
    }

    /** {@return 開始事件記錄的輸入 Token 數} */
    public int getInputTokens() {
        return inputTokens.get();
    }

    /** {@return 最近一次大於零的累計輸出 Token 數} */
    public int getOutputTokens() {
        return outputTokens.get();
    }

    /** {@return cache creation tokens observed in message_start} */
    public int getCacheCreationTokens() { return cacheCreationTokens.get(); }

    /** {@return cache read tokens observed in message_start} */
    public int getCacheReadTokens() { return cacheReadTokens.get(); }

    /** {@return 開始事件中的模型名稱，尚未取得時為 null} */
    public String getModel() {
        return model.get();
    }

    /** {@return 上游訊息識別碼，尚未取得時為 null} */
    public String getMessageId() {
        return messageId.get();
    }

    /** {@return 最後收到的停止原因，尚未取得時為 null} */
    public String getStopReason() {
        return stopReason.get();
    }

    /** {@return 建立統計狀態至今經過的毫秒數} */
    public long getLatencyMs() {
        return System.currentTimeMillis() - startTime;
    }
}
