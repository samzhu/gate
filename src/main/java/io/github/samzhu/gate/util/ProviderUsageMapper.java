package io.github.samzhu.gate.util;

import java.time.Instant;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import io.github.samzhu.gate.model.UsageEventData;

/**
 * 從供應商回應的 usage 節點建立 共用用量資料。
 *
 * <p>此型別只讀取 usage 子樹，避免把對話內容或其他回應 metadata 放進事件。
 */
public final class ProviderUsageMapper {

    private ProviderUsageMapper() {}

    /**
     * 解析 Anthropic Messages 回應的用量。
     *
     * @param root Anthropic response JSON
     * @param userId Gate 使用者識別碼
     * @param stream 是否串流
     * @param status 請求結果
     * @param latencyMs 請求耗時
     * @param traceId Gate trace ID
     * @param keyAlias Anthropic key alias
     * @param requestId 上游 request-id
     * @param objectMapper JSON parser
     * @return 只含共用欄位與 usage 子樹的事件資料
     */
    public static UsageEventData anthropic(JsonNode root, String userId, boolean stream, String status,
            long latencyMs, String traceId, String keyAlias, String requestId, ObjectMapper objectMapper) {
        JsonNode usage = root == null ? null : root.get("usage");
        Integer input = integer(usage, "input_tokens");
        Integer created = integer(usage, "cache_creation_input_tokens");
        Integer read = integer(usage, "cache_read_input_tokens");
        Integer output = integer(usage, "output_tokens");
        Integer commonInput = input != null && created != null && read != null ? input + created + read : null;
        return new UsageEventData(userId, Instant.now(), value(root, "model"), stream, status,
            latencyMs, traceId, keyAlias, errorType(root), value(root, "stop_reason"), "anthropic",
            value(root, "id"), requestId, commonInput, output, read, created,
            null, UsageDataSanitizer.sanitize(usage, objectMapper));
    }

    /**
     * 解析 OpenAI Responses 回應的 usage。
     *
     * @param root OpenAI response JSON
     * @param userId Gate 使用者識別碼
     * @param stream 是否串流
     * @param status 請求結果
     * @param latencyMs 請求耗時
     * @param traceId Gate trace ID
     * @param keyAlias OpenAI key alias
     * @param requestId 上游 x-request-id
     * @return 只含共用欄位與 usage 子樹的事件資料
     */
    public static UsageEventData openai(JsonNode root, String userId, boolean stream, String status,
            long latencyMs, String traceId, String keyAlias, String requestId, ObjectMapper objectMapper) {
        JsonNode usage = root == null ? null : root.get("usage");
        Integer input = integer(usage, "input_tokens");
        Integer output = integer(usage, "output_tokens");
        Integer cached = integer(child(usage, "input_tokens_details"), "cached_tokens");
        Integer reasoning = integer(child(usage, "output_tokens_details"), "reasoning_tokens");
        String responseId = value(root, "id");
        JsonNode error = root == null ? null : root.get("error");
        String errorType = value(error, "code");
        if (errorType == null) errorType = value(error, "type");
        String stopReason = value(root, "status");
        return new UsageEventData(userId, Instant.now(), value(root, "model"), stream, status,
            latencyMs, traceId, keyAlias, errorType, stopReason, "openai", responseId, requestId,
            input, output, cached, null, reasoning,
            UsageDataSanitizer.sanitize(usage, objectMapper));
    }

    private static JsonNode child(JsonNode node, String key) {
        return node == null ? null : node.get(key);
    }

    private static String value(JsonNode node, String key) {
        JsonNode value = child(node, key);
        return value == null || value.isNull() ? null : value.asString();
    }

    private static Integer integer(JsonNode node, String key) {
        JsonNode value = child(node, key);
        return value == null || value.isNull() || !value.isIntegralNumber()
                || !value.canConvertToInt() || value.asInt() < 0 ? null : value.asInt();
    }

    private static String errorType(JsonNode root) {
        return value(child(root, "error"), "type");
    }
}
