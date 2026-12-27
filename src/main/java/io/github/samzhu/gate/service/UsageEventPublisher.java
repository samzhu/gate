package io.github.samzhu.gate.service;

import java.net.URI;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.UUID;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.cloud.function.cloudevent.CloudEventMessageBuilder;
import org.springframework.cloud.stream.function.StreamBridge;
import org.springframework.messaging.Message;
import org.springframework.stereotype.Service;

import io.github.samzhu.gate.model.UsageEventData;

/** 發布單一格式的 CloudEvents binary mode 用量事件。 */
@Service
public class UsageEventPublisher {
    private static final Logger log = LoggerFactory.getLogger(UsageEventPublisher.class);
    private static final String BINDING_NAME = "usageEvent-out-0";
    private static final URI EVENT_SOURCE = URI.create("/gate/usage");

    private final StreamBridge streamBridge;

    /**
     * 建立用量事件 publisher。
     * @param streamBridge Spring Cloud Stream 訊息橋接器
     */
    public UsageEventPublisher(StreamBridge streamBridge) {
        this.streamBridge = streamBridge;
    }

    /**
     * 發布一筆用量事件。發布失敗不改寫已轉送的用戶端回應。
     * @param data 共用格式用量資料
     */
    public void publish(UsageEventData data) {
        try {
            String eventId = data.traceId() == null ? UUID.randomUUID().toString() : data.traceId();
            OffsetDateTime eventTime = data.eventTime() == null
                ? OffsetDateTime.now(ZoneOffset.UTC)
                : OffsetDateTime.ofInstant(data.eventTime(), ZoneOffset.UTC);
            Message<UsageEventData> message = CloudEventMessageBuilder.withData(data)
                .setId(eventId)
                .setType("io.github.samzhu.gate.usage")
                .setSource(EVENT_SOURCE)
                .setTime(eventTime)
                .setSubject(data.userId())
                .setDataContentType("application/json")
                .build();
            if (!streamBridge.send(BINDING_NAME, message)) {
                log.warn("訊息通道未接受用量事件 traceId={}", eventId);
            }
        } catch (Exception e) {
            log.error("用量事件發布失敗 type={}, traceId={}",
                e.getClass().getSimpleName(), data == null ? null : data.traceId());
        }
    }
}
