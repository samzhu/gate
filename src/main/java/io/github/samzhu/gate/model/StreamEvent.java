package io.github.samzhu.gate.model;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonProperty;

/**
 * Claude API SSE 串流事件資料結構
 *
 * <p>解析 Claude Streaming API 回應中的各種事件類型，主要事件包含：
 * <ul>
 *   <li>{@code message_start} - 訊息開始，包含 input_tokens、model、message id</li>
 *   <li>{@code content_block_start} - 內容區塊開始</li>
 *   <li>{@code content_block_delta} - 內容區塊增量（串流文字）</li>
 *   <li>{@code content_block_stop} - 內容區塊結束</li>
 *   <li>{@code message_delta} - 訊息增量，包含 output_tokens、stop_reason</li>
 *   <li>{@code message_stop} - 訊息結束</li>
 *   <li>{@code error} - 錯誤事件</li>
 * </ul>
 *
 * <p>Token 用量提取位置：
 * <ul>
 *   <li>input_tokens - 從 {@code message_start.message.usage.input_tokens}</li>
 *   <li>output_tokens - 從 {@code message_delta.usage.output_tokens}</li>
 *   <li>cache_creation_input_tokens - 從 {@code message_start.message.usage}</li>
 *   <li>cache_read_input_tokens - 從 {@code message_start.message.usage}</li>
 * </ul>
 *
 * @param type 上游資料中的事件類型
 * @param message 訊息開始時的詳細資料
 * @param delta 本次更新的內容或結束原因
 * @param usage 訊息更新時的累計用量
 * @param index 內容區塊序號
 * @param contentBlock 區塊開始時的內容
 * @see io.github.samzhu.gate.util.SseParser
 * @see io.github.samzhu.gate.util.TokenExtractor
 * @see <a href="https://platform.claude.com/docs/en/build-with-claude/streaming">Claude Streaming</a>
 */
@JsonIgnoreProperties(ignoreUnknown = true)
public record StreamEvent(
    String type,
    Message message,
    Delta delta,
    Usage usage,
    Integer index,
    @JsonProperty("content_block")
    ContentBlock contentBlock
) {
    /**
     * 開始事件中的訊息資訊。
     *
     * @param id 訊息識別碼
     * @param type 訊息類型
     * @param role 訊息角色
     * @param model 模型名稱
     * @param stopReason 結束原因，開始時通常為空
     * @param usage 初始用量與快取用量
     */
    @JsonIgnoreProperties(ignoreUnknown = true)
    public record Message(
        String id,
        String type,
        String role,
        String model,
        @JsonProperty("stop_reason")
        String stopReason,
        Usage usage
    ) {}

    /**
     * 上游推送的局部更新。
     *
     * @param type 更新類型
     * @param text 新增的文字，不應寫入日誌
     * @param stopReason 模型停止產生內容的原因
     */
    @JsonIgnoreProperties(ignoreUnknown = true)
    public record Delta(
        String type,
        String text,
        @JsonProperty("stop_reason")
        String stopReason
    ) {}

    /**
     * 上游回報的用量，未回報的欄位可為空。
     *
     * @param inputTokens 輸入用量
     * @param outputTokens 累計輸出用量
     * @param cacheCreationInputTokens 建立快取的用量
     * @param cacheReadInputTokens 讀取快取的用量
     */
    @JsonIgnoreProperties(ignoreUnknown = true)
    public record Usage(
        @JsonProperty("input_tokens")
        Integer inputTokens,
        @JsonProperty("output_tokens")
        Integer outputTokens,
        @JsonProperty("cache_creation_input_tokens")
        Integer cacheCreationInputTokens,
        @JsonProperty("cache_read_input_tokens")
        Integer cacheReadInputTokens
    ) {}

    /**
     * 串流中的單一內容區塊。
     *
     * @param type 區塊類型
     * @param text 區塊文字，不應寫入日誌
     */
    @JsonIgnoreProperties(ignoreUnknown = true)
    public record ContentBlock(
        String type,
        String text
    ) {}

    /**
     * 是否為 message_start 事件
     *
     * @return 訊息開始事件回傳 true
     */
    public boolean isMessageStart() {
        return "message_start".equals(type);
    }

    /**
     * 是否為 message_delta 事件
     *
     * @return 訊息更新事件回傳 true
     */
    public boolean isMessageDelta() {
        return "message_delta".equals(type);
    }

    /**
     * 是否為 message_stop 事件
     *
     * @return 訊息結束事件回傳 true
     */
    public boolean isMessageStop() {
        return "message_stop".equals(type);
    }

    /**
     * 從 message_start 事件取得 input_tokens
     *
     * @return 輸入 Token 數，缺少時此存取方法回傳 0，原始欄位仍可為 null
     */
    public int getInputTokens() {
        if (isMessageStart() && message != null && message.usage() != null) {
            return message.usage().inputTokens() != null ? message.usage().inputTokens() : 0;
        }
        return 0;
    }

    /**
     * 從 message_delta 事件取得 output_tokens
     *
     * @return 累計輸出 Token 數，缺少時此存取方法回傳 0，原始欄位仍可為 null
     */
    public int getOutputTokens() {
        if (isMessageDelta() && usage != null) {
            return usage.outputTokens() != null ? usage.outputTokens() : 0;
        }
        return 0;
    }

    /**
     * 從 message_start 事件取得 model
     *
     * @return 模型名稱，缺少時為 null
     */
    public String getModel() {
        if (isMessageStart() && message != null) {
            return message.model();
        }
        return null;
    }

    /**
     * 從 message_start 事件取得 cache_creation_input_tokens
     *
     * @return 建立快取的 Token 數，缺少時此存取方法回傳 0，原始欄位仍可為 null
     */
    public int getCacheCreationTokens() {
        if (isMessageStart() && message != null && message.usage() != null) {
            return message.usage().cacheCreationInputTokens() != null
                ? message.usage().cacheCreationInputTokens() : 0;
        }
        return 0;
    }

    /**
     * 從 message_start 事件取得 cache_read_input_tokens
     *
     * @return 快取命中的 Token 數，缺少時此存取方法回傳 0，原始欄位仍可為 null
     */
    public int getCacheReadTokens() {
        if (isMessageStart() && message != null && message.usage() != null) {
            return message.usage().cacheReadInputTokens() != null
                ? message.usage().cacheReadInputTokens() : 0;
        }
        return 0;
    }

    /**
     * 從 message_start 事件取得 message id
     *
     * @return 上游訊息識別碼，缺少時為 null
     */
    public String getMessageId() {
        if (isMessageStart() && message != null) {
            return message.id();
        }
        return null;
    }

    /**
     * 從 message_delta 事件取得 stop_reason
     *
     * @return 停止原因，缺少時為 null
     */
    public String getStopReason() {
        if (isMessageDelta() && delta != null) {
            return delta.stopReason();
        }
        return null;
    }

    /**
     * 是否為 error 事件
     *
     * @return 上游錯誤事件回傳 true
     */
    public boolean isError() {
        return "error".equals(type);
    }
}
