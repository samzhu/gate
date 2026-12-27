package io.github.samzhu.gate.model;

import java.time.Instant;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;
import tools.jackson.databind.JsonNode;

/**
 * Gate 與 Ledger 共用的多供應商用量事件資料。
 *
 * @param userId Gate Access Token 的 subject
 * @param eventTime 事件時間
 * @param model 上游模型名稱
 * @param stream 是否使用串流
 * @param status 請求結果
 * @param latencyMs 請求耗時
 * @param traceId Gate trace ID
 * @param keyAlias 上游金鑰別名
 * @param errorType 上游或 Gate 錯誤類型
 * @param stopReason 上游停止原因
 * @param provider 上游供應商
 * @param responseId 上游回應識別碼
 * @param requestId 上游請求識別碼
 * @param inputTokens 共用輸入用量，包含快取
 * @param outputTokens 共用輸出用量，包含推理
 * @param cacheReadTokens 快取讀取明細
 * @param cacheCreationTokens 快取建立明細
 * @param reasoningTokens 推理明細
 * @param rawUsage 僅含供應商 usage 節點
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
public record UsageEventData(
    @JsonProperty("user_id") String userId,
    @JsonProperty("event_time") Instant eventTime,
    String model,
    boolean stream,
    String status,
    @JsonProperty("latency_ms") Long latencyMs,
    @JsonProperty("trace_id") String traceId,
    @JsonProperty("key_alias") String keyAlias,
    @JsonProperty("error_type") String errorType,
    @JsonProperty("stop_reason") String stopReason,
    String provider,
    @JsonProperty("response_id") String responseId,
    @JsonProperty("request_id") String requestId,
    @JsonProperty("input_tokens") Integer inputTokens,
    @JsonProperty("output_tokens") Integer outputTokens,
    @JsonProperty("cache_read_tokens") Integer cacheReadTokens,
    @JsonProperty("cache_creation_tokens") Integer cacheCreationTokens,
    @JsonProperty("reasoning_tokens") Integer reasoningTokens,
    @JsonProperty("raw_usage") JsonNode rawUsage
) {}
