package io.github.samzhu.gate.service;

import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import io.github.samzhu.gate.config.AnthropicProperties;
import io.github.samzhu.gate.config.ApiKeyConfig;

/**
 * API Key 輪換服務
 *
 * <p>使用 Round Robin（循環輪換）策略分配 Anthropic API Key，實現：
 * <ul>
 *   <li>負載分散：將請求平均分配到多組 API Key</li>
 *   <li>配額管理：避免單一 Key 過快達到 Rate Limit</li>
 *   <li>容錯能力：支援多組 Key 備援</li>
 * </ul>
 *
 * <p>執行緒安全：使用 {@link AtomicInteger} 確保並發存取時的正確性。
 *
 * @see ApiKeyConfig
 * @see ApiKeySelection
 */
@Service
public class ApiKeyRotationService {

    private static final Logger log = LoggerFactory.getLogger(ApiKeyRotationService.class);

    private final List<ApiKeyConfig> apiKeys;
    private final AtomicInteger counter = new AtomicInteger(0);

    /**
     * 依設定順序輪流選取金鑰。空清單允許服務啟動，但無法轉送請求。
     *
     * @param properties 上游連線與金鑰設定
     */
    public ApiKeyRotationService(AnthropicProperties properties) {
        this.apiKeys = properties.keys();
        if (apiKeys == null || apiKeys.isEmpty()) {
            log.warn("尚未設定上游金鑰，請檢查 anthropic.api.keys");
        } else {
            log.info("已載入上游金鑰 count={}, aliases={}",
                apiKeys.size(),
                apiKeys.stream().map(ApiKeyConfig::alias).toList());
        }
    }

    /**
     * Round Robin 策略取得下一個 API Key 及其 alias
     *
     * @return ApiKeySelection 包含 key 和 alias，若無配置則返回 null
     */
    public ApiKeySelection getNextApiKey() {
        if (apiKeys == null || apiKeys.isEmpty()) {
            return null;
        }
        int index = Math.abs(counter.getAndIncrement() % apiKeys.size());
        ApiKeyConfig config = apiKeys.get(index);
        return new ApiKeySelection(config.value(), config.alias());
    }

    /**
     * 查詢已設定的金鑰數量。
     *
     * @return 金鑰清單長度，未設定時回傳 0
     */
    public int getKeyCount() {
        return apiKeys != null ? apiKeys.size() : 0;
    }

    /**
     * 檢查是否已設定上游金鑰。
     *
     * @return 至少設定一組金鑰時回傳 {@code true}
     */
    public boolean hasAvailableKeys() {
        return apiKeys != null && !apiKeys.isEmpty();
    }
}
