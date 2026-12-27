# Token Usage Tracking 功能計劃書

## 文件資訊
- **版本**: 1.1.0
- **建立日期**: 2025-11-26
- **最後更新**: 2026-12-25
- **功能**: Token 用量追蹤與事件發佈

---

## 1. 功能概述

### 1.1 目標
從 LLM Gateway 代理的每個請求中擷取 Token 用量資訊，透過 CloudEvents 格式發佈到訊息佇列，供下游服務進行用量分析、成本計算和計費處理。

### 1.2 核心需求
- 從 OAuth2 JWT Token 的 `sub` claim 識別用戶
- 擷取串流 (SSE) 和非串流回應中的 Token 用量
- 使用 CloudEvents v1.0 規範格式化事件
- 透過 Spring Cloud Stream 發佈到 RabbitMQ (本地) / GCP Pub/Sub (生產)

### 1.3 現有實作狀態

| 元件 | 狀態 | 說明 |
|------|------|------|
| `UsageEventData.java` | ✅ 已實作 | 用量事件資料結構 |
| `UsageEventPublisher.java` | ✅ 已實作 | CloudEvents 發佈服務 |
| `StreamingProxyHandler.java` | ✅ 已實作 | 串流用量追蹤 |
| `TokenExtractor.java` | ✅ 已實作 | SSE Token 提取 |
| `SseParser.java` | ✅ 已實作 | SSE 事件解析 |
| 非串流用量追蹤 | ✅ 已實作 | 從 JSON 回應擷取用量 |
| Key Alias 配置 | ✅ 已實作 | 事件帶有本次輪替的金鑰別名 |
| OpenAI Responses | ✅ 已實作 | 只在獨立 OpenAI key 設定時啟用 |
| 多供應商用量 | ✅ 已實作 | 單一 `io.github.samzhu.gate.usage` 格式 |

### JWT 身分與用量歸屬

2026-12-23 以 Spring Boot 4.2.1、Spring Security 7.2.1 驗證。甲的串流尚未結束，乙的 JSON 回應先完成時，兩筆用量仍須記到各自的帳號。Gate 從 Spring Security 已驗證的 JWT 取得 `sub`。用量事件採 CloudEvents 二進位模式，`ce-subject` 在訊息標頭，`user_id` 在 JSON 本文。

| 輸入 | 預期的身分來源與結果 |
| --- | --- |
| 甲的 SSE 請求，`sub="tenant-a\|001"` | 甲的事件在乙之後發布，兩個欄位都是甲的 ID |
| 乙的 JSON 請求，`sub="tenant-b\|002"` | 兩個欄位都是乙的 ID，使用乙的上游請求識別碼和金鑰別名 |
| `sub="000072"`，上游回傳 400 | 錯誤事件保留字串及前導零 |
| JWT 的 `user_id`、`email`，HTTP 的 `X-User-Id` 或 `metadata.user_id` | 不得覆寫用量歸屬。原始請求本文會轉送，`Authorization` 和 `X-User-Id` 不會送往 Anthropic |
| JWT 過期、尚未生效（`nbf` 在 10 分鐘後）、簽章不符或未帶憑證 | HTTP 401，沒有上游請求或用量事件 |

**已知限制**　目前沒有另外要求 `sub` 必須是非空字串。實測通過用途與簽章驗證的 Access Token 省略 `sub` 或設為 `null` 時仍能呼叫上游，事件沒有 `ce-subject`，JSON 的 `user_id` 為 `null`。空字串與空白原樣保留，數字 123 會轉成字串 `"123"`。這些案例記錄目前行為。若要拒絕無法歸屬的請求，需先決定哪些既有用戶端可接受改為 401。

#### OmniHubs 權杖相容性

2026-12-23 決定代理入口只接受 Access Token。先前同一把金鑰簽發的 ID Token 可取得 200。現在 `POST /v1/messages` 與 `POST /v1/messages/count_tokens` 遇到 ID Token 或無法確認用途的權杖，都應回 401，不送上游、不發布事件。用量歸屬與 429 重試不變。

1. 使用者透過 [gate-cli 登入](https://github.com/samzhu/gate-cli/blob/1c7cac434071f354d1520875cf09e25f62078d79/src/main/java/io/github/samzhu/gate/command/ConnectionCommands.java)。CLI 取出 `access_token`，在 [Claude Code 設定](https://github.com/samzhu/gate-cli/blob/1c7cac434071f354d1520875cf09e25f62078d79/src/main/java/io/github/samzhu/gate/model/ClaudeSettings.java) 寫入 `ANTHROPIC_BASE_URL` 與不含 Bearer 前綴的 `ANTHROPIC_AUTH_TOKEN`。
2. Claude Code 呼叫 Gate，送出 `Authorization: Bearer <access_token>`。Gate 接受有 `exp` 且 JOSE 標頭 `typ` 為 `at+jwt` 或 `application/at+jwt` 的 JWT。若有 `token_use`，只允許 `access`。沿用 Spring Security 的簽章與時間驗證。
3. Gate 使用自己的上游金鑰轉送請求，不傳送 Claude Code 的 Bearer 憑證。訊息用量事件的使用者取自該 Access Token 的 `sub`。

採用 [RFC 9068 第 4 節](https://www.rfc-editor.org/rfc/rfc9068.html#section-4) 的用途標記。2026-12-04 的 OmniHubs 樣本均無 `typ`，兩個 Access Token 與一個 ID Token 都會回 401。`typ=JWT` 也不接受。發行者必須在簽發時標記用途，CLI 不得自行修改已簽章的權杖。登入要求的 `openid`、回應欄位 `token_type=Bearer` 和 JWT 的 `scope` 都不能代替用途標記。

Gate 與 `gate-cli` 共用一個 OAuth client ID。部署時設定 `GATE_OAUTH_CLIENT_ID` 或 Spring Boot 的 `spring.security.oauth2.resourceserver.jwt.audiences`，只填該 ID。Gate 不需要 client secret。JWT 的 `aud` 必須等於該 ID 或為包含該 ID 的陣列。未設定、設定多個預期 ID，或權杖的受眾不符時，兩個代理端點回 401。此規則依 OmniHubs 以 client ID 作為 audience 的樣本制定，仍需在實際 Gate 環境確認核發結果。

可另設定 `spring.security.oauth2.resourceserver.jwt.issuer-uri` 限定發行者。未設定時依現有 JWKS 信任來源驗簽。未指定必要 API scope，未實作 RFC 9068 的全部要求。請勿套用 CIW 的 client ID 或 Workspace 權限。

`recordsCurrentSubjectConversion` 另以五種異常 `sub` 分別呼叫 JSON、SSE 與計數路徑。前兩者核對事件身分，計數請求核對零事件。這些異常輸入均為合成案例。

#### 重跑方式

[GatewayIntegrationTests](../src/test/java/io/github/samzhu/gate/GatewayIntegrationTests.java) 使用真正的 JWT 解碼器、本機模擬上游與測試訊息通道。[TestJwtIssuer](../src/test/java/io/github/samzhu/gate/TestJwtIssuer.java) 預設產生一次性金鑰，無須 Docker 或外部帳號。以下指令在儲存庫根目錄執行。

```bash
./gradlew test --tests '*GatewayIntegrationTests'
```

需要手動調整 JWT 欄位時，使用 [NAV Mock OAuth2 Server 8.1.0](https://github.com/navikt/mock-oauth2-server#request-mappings-via-json_config) 與獨立的 [compose.auth.yaml](../compose.auth.yaml)。測試服務只綁定本機 8090。呼叫者可自行指定身分，切勿將其金鑰加入正式環境。

```bash
docker compose -p gate-jwt-acceptance -f compose.auth.yaml up -d
curl -fsS --retry 10 --retry-all-errors --retry-delay 1 http://127.0.0.1:8090/gate/jwks >/dev/null
./gradlew test -PmockAuth=true --tests '*GatewayIntegrationTests' --rerun
```

使用 `-PmockAuth=true` 時，測試將模擬伺服器的公鑰加入暫時 JWKS，從 `/gate/token` 取得 `typ=JWT` 的權杖。即使該權杖帶有 `scope` 且簽章有效，兩個端點都必須回 401。成功案例由本機測試金鑰簽發 `at+jwt`。

手動切換使用者只需替換下列 `subject` 的值。其他欄位可修改 Compose 的 `claims` 再執行一次 `up -d`。下例僅顯示測試欄位，解碼方便檢視，驗簽由上述 Gate 測試負責。

```bash
curl -fsS -u gate:local -d grant_type=client_credentials \
  --data-urlencode 'subject=tenant-a|001' http://127.0.0.1:8090/gate/token |
  python3 -c 'import base64,json,sys
part = json.load(sys.stdin)["access_token"].split(".")[1]
claims = json.loads(base64.urlsafe_b64decode(part + "=="))
print({k: claims.get(k) for k in ("sub", "user_id", "email", "aud")})'

docker compose -p gate-jwt-acceptance -f compose.auth.yaml down
```

---

## 2. 資料結構設計

### 2.1 CloudEvents 格式

根據 [CloudEvents Specification v1.0.2](https://github.com/cloudevents/spec/blob/v1.0.2/cloudevents/spec.md)，事件結構如下：

```json
{
  "specversion": "1.0",
  "id": "4c71578c899ae6249e5b70d07900fc93",
  "type": "io.github.samzhu.gate.usage",
  "source": "/gate/usage",
  "subject": "user-uuid-12345",
  "time": "2025-11-26T10:30:00.000Z",
  "datacontenttype": "application/json",
  "data": {
    "user_id": "user-uuid-12345",
    "event_time": "2025-11-26T10:30:00.000Z",
    "model": "claude-sonnet-4-5-20250929",
    "provider": "anthropic",
    "response_id": "msg_016pGU1jGmczbq7p4JTfAqmn",
    "input_tokens": 30,
    "output_tokens": 148,
    "cache_creation_tokens": 0,
    "cache_read_tokens": 0,
    "latency_ms": 7257,
    "stream": true,
    "stop_reason": "end_turn",
    "status": "success",
    "key_alias": "primary",
    "trace_id": "4c71578c899ae6249e5b70d07900fc93"
  }
}
```

### 2.2 CloudEvents 屬性說明

#### 必要屬性 (Required)

| 屬性 | 類型 | 說明 | 範例 |
|------|------|------|------|
| `specversion` | String | CloudEvents 規範版本 | `"1.0"` |
| `id` | String | 追蹤識別碼，缺少時使用 UUID | `"4c71578c899ae6249e5b70d07900fc93"` |
| `type` | String | 事件類型 (reverse-DNS 格式) | `"io.github.samzhu.gate.usage"` |
| `source` | URI-reference | 事件來源 | `"/gate/usage"` |

#### 選用屬性 (Optional)

| 屬性 | 類型 | 說明 | 範例 |
|------|------|------|------|
| `subject` | String | 事件主體 (JWT sub claim) | `"user-uuid-12345"` |
| `time` | Timestamp | 事件產生時間 (RFC 3339) | `"2025-11-26T10:30:00.000Z"` |
| `datacontenttype` | String | Data 內容類型 | `"application/json"` |

### 2.3 Data Payload 欄位設計

參考以下來源設計 data payload：

1. **[Anthropic Messages API](https://platform.claude.com/docs/en/api/messages/create)** - 官方 API 回應結構
2. **[Anthropic Streaming](https://platform.claude.com/docs/en/build-with-claude/streaming)** - SSE 事件格式
3. **市場 LLM Gateway 方案** ([LiteLLM](https://docs.litellm.ai/docs/proxy/virtual_keys), [Langfuse](https://langfuse.com/docs/observability/features/token-and-cost-tracking), Helicone)

#### 現有欄位 (UsageEventData.java)

| 欄位 | 類型 | 說明 | 來源 |
|------|------|------|------|
| `user_id` | String | 用量歸屬的使用者，可能為 null | 已驗證 JWT 的 `sub`，與 `ce-subject` 相同 |
| `event_time` | Timestamp | 產生用量事件的時間 | 與 `ce-time` 表示同一時間點 |
| `model` | String | 模型名稱 | SSE `message_start.message.model` |
| `provider` | String | 上游供應商 | Gate 固定路由 |
| `input_tokens` | Integer | 包含快取的共用輸入量，未知時省略 | Anthropic 三種輸入明細總和或 OpenAI `usage.input_tokens` |
| `output_tokens` | Integer | 包含推理的共用輸出量，未知時省略 | 上游 usage |
| `cache_creation_tokens` | Integer | 快取建立明細 | Anthropic `cache_creation_input_tokens` |
| `cache_read_tokens` | Integer | 快取讀取明細 | Anthropic 或 OpenAI usage |
| `latency_ms` | long | 回應延遲 (毫秒) | Gateway 計算 |
| `stream` | boolean | 是否為串流請求 | Request body |
| `status` | String | 請求狀態 | `"success"` / `"error"` |

#### 新增欄位

| 欄位 | 類型 | 說明 | 來源 | 可行性 |
|------|------|------|------|--------|
| `response_id` | String | 上游回應 ID | Anthropic message ID 或 OpenAI response ID |
| `request_id` | String | 上游 request ID | 供應商回應標頭 |
| `reasoning_tokens` | Integer | 推理用量明細 | OpenAI `output_tokens_details.reasoning_tokens` |
| `raw_usage` | Object | 原樣保留有限範圍的 usage 節點 | 只擷取供應商 usage，不含對話或憑證 |
| `stop_reason` | String | 結束原因 | SSE `message_delta.delta.stop_reason` | ✅ 確定 |
| `key_alias` | String | API Key 別名 | Gateway 配置 | ✅ 確定 |
| `error_type` | String | 錯誤類型 | SSE `error.error.type` | ✅ 確定 |
| `trace_id` | String | OpenTelemetry Trace ID | Micrometer Tracer | ✅ 確定 |

#### stop_reason 可能值

根據 [Anthropic API 文件](https://platform.claude.com/docs/en/api/messages/create)：

| 值 | 說明 |
|----|------|
| `end_turn` | 正常結束 |
| `max_tokens` | 達到 token 上限 |
| `stop_sequence` | 觸發停止序列 |
| `tool_use` | 需要呼叫工具 |
| `pause_turn` | 暫停 (extended thinking) |
| `refusal` | 拒絕回應 |

### 2.4 共用用量事件資料

Gate 以 `UsageEventData` record 發布單一格式。`Integer` 用量欄位允許 null，Jackson 會省略 null 欄位。實際定義見 [`UsageEventData.java`](../src/main/java/io/github/samzhu/gate/model/UsageEventData.java)。`raw_usage` 經過 `UsageDataSanitizer` 過濾，只留下數字、巢狀數字及官方分類欄位。

### 跨供應商用量事件提案

2026-12-25 查核 Anthropic Messages 與 OpenAI Responses。Gate 現在只發布 `io.github.samzhu.gate.usage`，沿用 `usageEvent-out-0` 與 `llm-gateway-usage`。歷史事件不刪除、不回填。

一次 Codex 操作可能先呼叫工具，再送回結果。每個上游回應各記一筆事件，同一串流只記一筆。共用欄位讓 Ledger 不用解析供應商 JSON 就能按使用者、供應商與模型統計。

```json
{
  "provider": "openai",
  "input_tokens": 15000,
  "output_tokens": 800,
  "raw_usage": {
    "input_tokens": 15000,
    "input_tokens_details": { "cached_tokens": 12000 },
    "output_tokens": 800,
    "output_tokens_details": { "reasoning_tokens": 300 },
    "total_tokens": 15800
  }
}
```

#### 官方計數方式與 Gate 對應

| 來源 | 共用 `input_tokens`（含快取） | 共用 `output_tokens` | `raw_usage` |
| --- | --- | --- | --- |
| [OpenAI Responses](https://developers.openai.com/api/docs/guides/prompt-caching) | 直接取 input_tokens，內含 cached_tokens | 直接取 output_tokens，內含[推理用量](https://developers.openai.com/api/docs/guides/reasoning) | 非串流取 usage，串流取終止事件的 response.usage |
| [Anthropic Messages](https://platform.claude.com/docs/en/build-with-claude/prompt-caching) | input_tokens + cache_creation_input_tokens + cache_read_input_tokens | 直接取 output_tokens | 非串流取 usage。[串流](https://platform.claude.com/docs/en/build-with-claude/streaming)分別保存 message_start.message.usage 與最後一筆有用量的 message_delta.usage，鍵名為 message_start、message_delta。累計值不可逐筆相加 |

`data` 保留 `user_id`、`event_time`、`model`、`stream`、`status`、`latency_ms`、`trace_id`、`key_alias`、`error_type` 與 `stop_reason`。另含 `provider`、`response_id`、`request_id`、`input_tokens`、`output_tokens`、`cache_read_tokens`、`cache_creation_tokens`、`reasoning_tokens` 與 `raw_usage`。`provider` 由 Gate 的固定上游路由決定。Ledger 依供應商、模型與明細計價，不可把明細再加回共用總量。

`raw_usage` 只保留供應商 usage 節點的原名、巢狀結構與型別。不得收錄整份請求、回應、工具內容、憑證或任意用戶端 metadata。缺少用量時省略 `raw_usage`。共用數字只有在計數完整且為非負整數時才輸出。明確回報的 0 保留為 0。斷線時保留已收到的用量片段並標記未完成。

#### Ledger 相容性與驗收

Ledger 維護者需讓目前消費端保存 `raw_usage`，並確認彙總不會重複加快取與推理明細。Gate 只提供合成事件供 Ledger 驗收。

先讓 Ledger 支援 多供應商型別、儲存與彙總，驗證後再接入 Gate。舊消費端沒有依事件類型分流，驗證期間使用隔離通道，避免同一筆請求重複入帳。現階段只查閱程式，尚未實跑跨服務測試。

- OpenAI 輸入 15,000、輸出 800、快取 12,000、推理 300 時，共用數字仍是 15,000 與 800，明細保留在 `raw_usage`。
- Anthropic 未快取 2,000、建立 1,000、讀取 12,000 時，共用輸入是 15,000。串流輸出回報 200 後再回報 800 時只計 800。
- 429 最終回應只記安全日誌，不發布事件。重試後成功只發布一筆成功事件。缺少 usage 不發布數字或 `raw_usage`。
- 從 Gate HTTP 入口驗證串流與非串流、缺值、零值、斷線及敏感資訊遮蔽。比對 test binder 訊息與 Ledger 落庫後的 JSON。

---

## 3. API Key Alias 配置設計

### 3.1 設計理念

參考 [LiteLLM Virtual Keys](https://docs.litellm.ai/docs/proxy/virtual_keys) 的 `key_name` / `key_alias` 設計：
- 使用人類可讀的別名追蹤 API Key 使用
- 不暴露實際 API Key 值
- 即使 Key 更換，alias 可保持不變

### 3.2 配置結構

**application.yaml**:
```yaml
anthropic:
  api:
    base-url: https://api.anthropic.com
    keys:
      - alias: "primary"
        value: ${ANTHROPIC_KEY_PRIMARY:}
      - alias: "secondary"
        value: ${ANTHROPIC_KEY_SECONDARY:}
      - alias: "backup"
        value: ${ANTHROPIC_KEY_BACKUP:}
```

**application-secrets.yaml** (本地開發):
```yaml
anthropic:
  api:
    keys:
      - alias: "primary"
        value: sk-ant-api03-xxx...
      - alias: "secondary"
        value: sk-ant-api03-yyy...
```

### 3.3 配置類別

**ApiKeyConfig.java** (新增):
```java
package io.github.samzhu.gate.config;

/**
 * API Key 配置
 */
public record ApiKeyConfig(
    String alias,
    String value
) {
    public ApiKeyConfig {
        if (alias == null || alias.isBlank()) {
            throw new IllegalArgumentException("API Key alias cannot be blank");
        }
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException("API Key value cannot be blank");
        }
    }
}
```

**AnthropicProperties.java** (修改):
```java
package io.github.samzhu.gate.config;

import java.util.List;
import org.springframework.boot.context.properties.ConfigurationProperties;

@ConfigurationProperties(prefix = "anthropic.api")
public record AnthropicProperties(
    String baseUrl,
    List<ApiKeyConfig> keys    // 從 List<String> 改為 List<ApiKeyConfig>
) {
    public AnthropicProperties {
        if (baseUrl == null || baseUrl.isBlank()) {
            baseUrl = "https://api.anthropic.com";
        }
        if (keys == null) {
            keys = List.of();
        }
    }
}
```

### 3.4 ApiKeyRotationService 變更

**ApiKeySelection.java** (新增):
```java
package io.github.samzhu.gate.service;

/**
 * API Key 選擇結果
 */
public record ApiKeySelection(
    String key,
    String alias
) {}
```

**ApiKeyRotationService.java** (修改):
```java
@Service
public class ApiKeyRotationService {

    private final List<ApiKeyConfig> apiKeys;
    private final AtomicInteger counter = new AtomicInteger(0);

    public ApiKeyRotationService(AnthropicProperties properties) {
        this.apiKeys = properties.keys();
        // ...
    }

    /**
     * Round Robin 策略取得下一個 API Key 及其 alias
     */
    public ApiKeySelection getNextApiKey() {
        if (apiKeys == null || apiKeys.isEmpty()) {
            return null;
        }
        int index = Math.abs(counter.getAndIncrement() % apiKeys.size());
        ApiKeyConfig config = apiKeys.get(index);
        return new ApiKeySelection(config.value(), config.alias());
    }

    // ...
}
```

---

## 4. 與 Anthropic 資料匯出格式對照

| Anthropic 欄位 | Gate Event 欄位 | 對應說明 |
|----------------|-----------------|----------|
| `usage_date_utc` | CloudEvents `time` | 事件時間戳 |
| `model_version` | `data.model` | 模型名稱 |
| `api_key` | `data.key_alias` | 使用 alias 替代實際 key (安全) |
| `workspace` | CloudEvents `subject` | 用戶識別 (JWT sub) |
| `usage_type` | `data.stream` | 串流/非串流 |
| `context_window` | - | 不追蹤 (模型固定) |
| `usage_input_tokens_no_cache` | `data.raw_usage.input_tokens` | 共用 `input_tokens` 包含快取 |
| `usage_input_tokens_cache_write_5m` | `data.cache_creation_tokens` | Gate 保留供應商回報總量 |
| `usage_input_tokens_cache_write_1h` | `data.raw_usage` | 保留供應商 TTL 明細（若有回報） |
| `usage_input_tokens_cache_read` | `data.cache_read_tokens` | 快取讀取 |
| `usage_output_tokens` | `data.output_tokens` | 輸出 Token |
| `web_search_count` | - | 目前不支援 web search |

---

## 5. 實作計劃

### 5.1 Phase 1: API Key Alias 配置重構 (P0)

**目標**: 支援 Key Alias 配置結構

**新增檔案**:
- `src/main/java/io/github/samzhu/gate/config/ApiKeyConfig.java`
- `src/main/java/io/github/samzhu/gate/service/ApiKeySelection.java`

**修改檔案**:
- `src/main/java/io/github/samzhu/gate/config/AnthropicProperties.java`
- `src/main/java/io/github/samzhu/gate/service/ApiKeyRotationService.java`
- `src/main/java/io/github/samzhu/gate/filter/ApiKeyInjectionFilter.java`
- `src/main/resources/application.yaml`
- `config/application-secrets.yaml.example`

### 5.2 Phase 2: 增強 UsageEventData (P1)

**目標**: 新增追蹤欄位

**檔案變更**:
- `src/main/java/io/github/samzhu/gate/model/UsageEventData.java`

**新增欄位**:
```java
@JsonProperty("response_id") String responseId,
@JsonProperty("stop_reason") String stopReason,
@JsonProperty("key_alias") String keyAlias,
@JsonProperty("trace_id") String traceId,
@JsonProperty("error_type") String errorType
```

### 5.3 Phase 3: 擴充 StreamEvent 和 TokenExtractor (P1)

**目標**: 從 SSE 事件提取額外資訊

**修改檔案**:
- `src/main/java/io/github/samzhu/gate/model/StreamEvent.java` - 新增 getter
- `src/main/java/io/github/samzhu/gate/util/TokenExtractor.java` - 新增提取邏輯

**新增提取**:
- `message_start.message.id` → `messageId`
- `message_delta.delta.stop_reason` → `stopReason`

### 5.4 Phase 4: 傳遞 Key Alias 和 Trace ID (P1)

**目標**: 在 Filter 和 Handler 之間傳遞運維資訊

**檔案變更**:
- `src/main/java/io/github/samzhu/gate/filter/ApiKeyInjectionFilter.java`
- `src/main/java/io/github/samzhu/gate/handler/StreamingProxyHandler.java`

**實作方式**:
```java
// ApiKeyInjectionFilter 中
ApiKeySelection selection = apiKeyRotationService.getNextApiKey();
request.attributes().put("keyAlias", selection.alias());

// StreamingProxyHandler 中
String keyAlias = (String) request.attributes().get("keyAlias");
String traceId = tracer.currentSpan().context().traceId();
```

### 5.5 Phase 5: 實作非串流用量追蹤 (P2)

**目標**: 處理 `stream: false` 請求的用量追蹤

**新增檔案**:
- `src/main/java/io/github/samzhu/gate/handler/NonStreamingProxyHandler.java`

**實作要點**:
1. 解析完整 JSON 回應
2. 從 `usage` 物件提取 Token 資訊
3. 發佈用量事件

### 5.6 Phase 6: 路由分流配置 (P2)

**目標**: 區分串流/非串流請求到不同 Handler

**檔案變更**:
- `src/main/java/io/github/samzhu/gate/config/GatewayConfig.java`

---

## 6. SSE 事件處理流程

### 6.1 串流模式 Token 提取時機

```
┌─────────────────────┐
│   message_start     │ ──→ 提取: input_tokens, cache_*, model, message_id
└─────────────────────┘
          │
          ▼
┌─────────────────────┐
│ content_block_start │ ──→ 透傳 (不提取)
└─────────────────────┘
          │
          ▼
┌─────────────────────┐
│ content_block_delta │ ──→ 透傳 (不提取)
│      (多次)         │
└─────────────────────┘
          │
          ▼
┌─────────────────────┐
│  content_block_stop │ ──→ 透傳 (不提取)
└─────────────────────┘
          │
          ▼
┌─────────────────────┐
│   message_delta     │ ──→ 提取: output_tokens (累計), stop_reason
└─────────────────────┘
          │
          ▼
┌─────────────────────┐
│    message_stop     │ ──→ 觸發: 發佈用量事件
└─────────────────────┘
```

### 6.2 串流事件範例與提取欄位

**message_start** (提取 input_tokens, model, message_id):
```json
{
  "type": "message_start",
  "message": {
    "id": "msg_016pGU1jGmczbq7p4JTfAqmn",
    "model": "claude-sonnet-4-5-20250929",
    "usage": {
      "input_tokens": 30,
      "cache_creation_input_tokens": 0,
      "cache_read_input_tokens": 0,
      "output_tokens": 1,
      "service_tier": "standard"
    }
  }
}
```

**message_delta** (提取 output_tokens, stop_reason):
```json
{
  "type": "message_delta",
  "delta": {
    "stop_reason": "end_turn",
    "stop_sequence": null
  },
  "usage": {
    "output_tokens": 148
  }
}
```

**error** (提取 error_type):
```json
{
  "type": "error",
  "error": {
    "type": "overloaded_error",
    "message": "Overloaded"
  }
}
```

---

## 7. 下游服務分析支援

### 7.1 建議的分析維度

基於發佈的用量事件，下游服務可進行以下分析：

| 分析類型 | 使用欄位 | 說明 |
|----------|----------|------|
| **用戶用量** | `subject`, `input/output_tokens` | 依用戶彙總 Token 消耗 |
| **模型用量** | `model`, `input/output_tokens` | 依模型分析使用偏好 |
| **成本計算** | `model`, `input/output_tokens` | 結合定價計算成本 |
| **效能分析** | `latency_ms`, `stream` | 回應時間分析 |
| **快取效益** | `cache_read_tokens`, `input_tokens` | 快取命中率 |
| **錯誤分析** | `status`, `error_type` | 錯誤率和類型分布 |
| **API Key 負載** | `key_alias` | Key 使用分布 |
| **完成率** | `stop_reason` | 正常完成 vs 截斷 |
| **分散式追蹤** | `trace_id` | 關聯 OTel traces |

### 7.2 成本計算公式

`input_tokens` 已包含 Anthropic 快取用量，`cache_read_tokens` 與 `cache_creation_tokens` 是明細。成本計算時不要把明細加回共用輸入總量。

```
cost = input_tokens * input_price_per_token
     + cache_read_tokens * cache_read_price_per_token
     + cache_creation_tokens * cache_write_price_per_token
     + output_tokens * output_price_per_token
```

**Claude 模型定價參考** (2025-11):

| 模型 | Input (per 1M) | Output (per 1M) | Cache Read | Cache Write |
|------|----------------|-----------------|------------|-------------|
| Claude Opus 4 | $15.00 | $75.00 | $1.50 | $18.75 |
| Claude Sonnet 4 | $3.00 | $15.00 | $0.30 | $3.75 |
| Claude Haiku 3.5 | $0.80 | $4.00 | $0.08 | $1.00 |

---

## 8. 測試計劃

### 8.1 單元測試

| 測試類別 | 測試重點 |
|----------|----------|
| `ApiKeyConfigTest` | 配置驗證、alias 必填檢查 |
| `ApiKeyRotationServiceTest` | Round Robin 正確性、alias 返回 |
| `UsageEventDataTest` | Builder 正確性、JSON 序列化 |
| `TokenExtractorTest` | SSE 事件解析、Token 累計、message_id/stop_reason 提取 |
| `UsageEventPublisherTest` | CloudEvents 格式、發佈邏輯 |

### 8.2 整合測試

| 測試情境 | 驗證項目 |
|----------|----------|
| 串流請求完整流程 | Token 提取正確、key_alias 正確、事件發佈成功 |
| 非串流請求流程 | JSON 解析正確、事件發佈成功 |
| 錯誤請求處理 | 錯誤狀態記錄、error_type 正確 |
| 快取命中場景 | cache_read_tokens 正確提取 |
| Key Alias 輪換 | Round Robin 正確、alias 對應正確 |

---

## 9. 配置需求

### 9.1 Anthropic API Key 配置

**application.yaml** (預設結構):
```yaml
anthropic:
  api:
    base-url: https://api.anthropic.com
    keys:
      - alias: "primary"
        value: ${ANTHROPIC_KEY_PRIMARY:}
      - alias: "secondary"
        value: ${ANTHROPIC_KEY_SECONDARY:}
```

**config/application-secrets.yaml.example**:
```yaml
# 複製此檔案為 application-secrets.yaml 並填入實際值
# 此檔案已加入 .gitignore，不會提交到版本控制
anthropic:
  api:
    keys:
      - alias: "primary"
        value: sk-ant-api03-your-key-here
      - alias: "secondary"
        value: sk-ant-api03-another-key-here
```

### 9.2 Spring Cloud Stream 配置

**application.yaml**:
```yaml
spring:
  cloud:
    stream:
      bindings:
        usageEvent-out-0:
          destination: llm-gateway-usage
          content-type: application/cloudevents+json
```

### 9.3 本地開發 (RabbitMQ)

**application-local.yaml**:
```yaml
spring:
  cloud:
    stream:
      binders:
        rabbit:
          type: rabbit
      bindings:
        usageEvent-out-0:
          binder: rabbit
  rabbitmq:
    host: localhost
    port: 5672
```

### 9.4 生產環境 (GCP Pub/Sub)

**application-gcp.yaml**:
```yaml
spring:
  cloud:
    stream:
      binders:
        pubsub:
          type: pubsub
      bindings:
        usageEvent-out-0:
          binder: pubsub
```

---

## 10. 風險與考量

### 10.1 效能考量

| 風險 | 緩解措施 |
|------|----------|
| SSE 解析增加延遲 | 最小化解析邏輯、避免額外記憶體分配 |
| 事件發佈阻塞 | 非同步發佈、發佈失敗不影響主流程 |
| 記憶體使用 | 串流處理，不緩存完整回應 |

### 10.2 可靠性考量

| 風險 | 緩解措施 |
|------|----------|
| 訊息遺失 | Pub/Sub at-least-once 語意、記錄 log |
| 解析失敗 | 容錯設計、只記錄事件類型與追蹤識別碼 |
| 下游服務故障 | 解耦設計、訊息佇列緩衝 |

### 10.3 配置遷移

現有配置格式 (`List<String>`) 需遷移至新格式 (`List<ApiKeyConfig>`)：

**舊格式** (不再支援):
```yaml
anthropic:
  api:
    keys:
      - sk-ant-xxx
      - sk-ant-yyy
```

**新格式** (必須):
```yaml
anthropic:
  api:
    keys:
      - alias: "primary"
        value: sk-ant-xxx
      - alias: "secondary"
        value: sk-ant-yyy
```

---

## 11. 參考資料

- [CloudEvents Specification v1.0.2](https://github.com/cloudevents/spec/blob/v1.0.2/cloudevents/spec.md)
- [CloudEvents Java SDK - Spring Integration](https://cloudevents.github.io/sdk-java/spring.html)
- [Spring Cloud Stream Reference](https://docs.spring.io/spring-cloud-stream/reference/spring-cloud-stream.html)
- [Anthropic Messages API](https://platform.claude.com/docs/en/api/messages/create)
- [Anthropic Streaming Messages](https://platform.claude.com/docs/en/build-with-claude/streaming)
- [LiteLLM Virtual Keys](https://docs.litellm.ai/docs/proxy/virtual_keys)
- [LiteLLM Spend Tracking](https://docs.litellm.ai/docs/proxy/cost_tracking)
- [Langfuse Token & Cost Tracking](https://langfuse.com/docs/observability/features/token-and-cost-tracking)

---

## 文件修訂歷史

| 版本 | 日期 | 作者 | 變更 |
|------|------|------|------|
| 1.0.0 | 2025-11-26 | AI 助理 | 初始版本建立 |
| 1.1.0 | 2025-11-26 | AI 助理 | 新增 Key Alias 設計；根據 Anthropic API 文件更新欄位可行性分析；將 `api_key_index` 改為 `key_alias`；新增配置類別設計 |
