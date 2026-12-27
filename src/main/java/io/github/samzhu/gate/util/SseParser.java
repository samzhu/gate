package io.github.samzhu.gate.util;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import tools.jackson.databind.ObjectMapper;

import io.github.samzhu.gate.model.StreamEvent;

/**
 * SSE（Server-Sent Events）事件解析工具
 *
 * <p>解析 Claude API 串流回應中的 SSE 格式資料，支援：
 * <ul>
 *   <li>提取 {@code data:} 行內容</li>
 *   <li>提取 {@code event:} 行類型</li>
 *   <li>將 JSON data 解析為 {@link StreamEvent} 物件</li>
 * </ul>
 *
 * <p>SSE 格式範例：
 * <pre>{@code
 * event: message_start
 * data: {"type":"message_start","message":{"id":"msg_xxx",...}}
 *
 * event: content_block_delta
 * data: {"type":"content_block_delta","delta":{"type":"text_delta","text":"Hello"}}
 * }</pre>
 *
 * @see StreamEvent
 * @see io.github.samzhu.gate.handler.StreamingProxyHandler
 * @see <a href="https://html.spec.whatwg.org/multipage/server-sent-events.html">SSE Specification</a>
 */
public class SseParser {

    private static final Logger log = LoggerFactory.getLogger(SseParser.class);

    private final ObjectMapper objectMapper;

    /**
     * 建立串流資料解析器。
     *
     * @param objectMapper 由應用程式提供的 JSON 解析器
     */
    public SseParser(ObjectMapper objectMapper) {
        this.objectMapper = objectMapper;
    }

    /**
     * 將已接合的 SSE 資料解析成用量事件，無法解析時仍可轉送原文。
     *
     * @param dataLine SSE 事件資料（已移除每行的欄位前綴）
     * @return StreamEvent，解析失敗返回 null
     */
    public StreamEvent parse(String dataLine) {
        if (dataLine == null || dataLine.isBlank() || "[DONE]".equals(dataLine.trim())) {
            return null;
        }

        try {
            return objectMapper.readValue(dataLine, StreamEvent.class);
        } catch (Exception e) {
            log.debug("無法解析串流用量，仍會轉送事件 type={}", e.getClass().getSimpleName());
            return null;
        }
    }

    /**
     * 取出單行資料，保留空字串以區分空資料與無關欄位。
     *
     * @param line 已移除行尾的 SSE 欄位
     * @return 資料內容，其他欄位回傳 {@code null}
     */
    public String extractData(String line) {
        return fieldValue(line, "data");
    }

    /**
     * 取出事件名稱，保留名稱中有意義的空白。
     *
     * @param line 已移除行尾的 SSE 欄位
     * @return 事件名稱，其他欄位回傳 {@code null}
     */
    public String extractEventType(String line) {
        return fieldValue(line, "event");
    }

    // SSE 允許省略冒號或冒號後的空格。只移除第一個空格，以免改寫資料。
    private String fieldValue(String line, String field) {
        if (field.equals(line)) {
            return "";
        }
        if (line == null || !line.startsWith(field + ":")) {
            return null;
        }
        int start = field.length() + 1;
        return line.substring(line.startsWith(" ", start) ? start + 1 : start);
    }
}
