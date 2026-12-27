# Codex 桌面版與 CLI 經 Gate 使用 OpenAI

2026-12-25 查核。Gate 已加入受 Access Token 保護的 `POST /v1/responses`，使用獨立 OpenAI key、固定設定的 Responses endpoint，並發布 Anthropic 與 OpenAI 共用格式用量事件。本文的桌面版與 CLI 設定仍是建議範例，未修改開發者 Codex 設定。

## 要驗收的使用者情境

開發者在 Codex 要求執行一個唯讀工具，並根據結果作答。開發者只向 Gate 證明身分。Gate 保管組織的 OpenAI 專案金鑰。模型要求執行工具後，Codex 在本機執行，將結果送回 Gate，再顯示最終回答。整段流程不需把 OpenAI 金鑰發給開發者。

| 連線 | 目的地 | 憑證 |
| --- | --- | --- |
| Codex → Gate | `POST https://gate.example.com/v1/responses` | Gate 認可的使用者 Access Token |
| Gate → OpenAI | `POST https://api.openai.com/v1/responses` | Gate 從伺服器端密鑰管理服務載入的 OpenAI API Key |

兩段都使用 `Authorization: Bearer`，Gate 必須重新建立上游標頭。不要轉送原始 Authorization、Cookie、x-api-key、OpenAI-Project 或 OpenAI-Organization。固定目的地主機與路徑，不接受用戶端指定的轉送 URL，不跟隨跨主機重新導向。OpenAI 的用量由該 API 專案承擔。這個設計不代轉 ChatGPT 登入憑證。

<a id="openai-input-output"></a>

## OpenAI 的輸入、輸出與用量

2026-12-27 查核。以「讀取檔案後回答」為例，**一次使用者操作可能產生多次模型請求**。每次都要分開看傳給模型的 `input`、模型產生的 `output`，以及上游統計的 `usage`。Gate 轉送前兩者，只把用量和必要的關聯資訊寫入事件。

### 一次請求怎麼讀

以下為合成範例，省略 HTTP 標頭。用戶端向 Gate 送出 `POST /v1/responses`。Gate [重建上游授權標頭](../src/main/java/io/github/samzhu/gate/handler/OpenAiResponsesHandler.java)，沿用 JSON 本文。範例模型須有存取權限。

```json
{
  "model": "gpt-5.4-mini",
  "input": "只回覆 OK",
  "stream": false,
  "store": false
}
```

下方節錄一般 JSON 回覆。數字僅用來說明欄位關係。依 [OpenAI 文字輸出指南](https://developers.openai.com/api/docs/guides/text)，讀取時要依序尋找 `output[]` 中的 `message`，再從 `content[]` 取出 `type=output_text` 項目的 `text`。首項可能是推理或工具呼叫。部分 SDK 提供的頂層 `output_text` 是便利屬性。

```json
{
  "id": "resp_example",
  "status": "completed",
  "output": [
    {
      "type": "message",
      "role": "assistant",
      "content": [{"type": "output_text", "text": "OK"}]
    }
  ],
  "usage": {
    "input_tokens": 24,
    "input_tokens_details": {"cached_tokens": 0},
    "output_tokens": 9,
    "output_tokens_details": {"reasoning_tokens": 8},
    "total_tokens": 33
  }
}
```

把 `stream` 改為 `true` 後，用戶端收到 [SSE 事件](https://developers.openai.com/api/docs/guides/streaming-responses)。以下節錄同一範例的文字片段與完成事件，省略其他事件和欄位。

```text
event: response.output_text.delta
data: {"type":"response.output_text.delta","delta":"OK"}

event: response.completed
data: {"type":"response.completed","response":{"id":"resp_example","status":"completed","usage":{"input_tokens":24,"input_tokens_details":{"cached_tokens":0},"output_tokens":9,"output_tokens_details":{"reasoning_tokens":8},"total_tokens":33}}}
```

用戶端可立即顯示 `delta`。一段文字結束時的 `response.output_text.done` 只代表該段結束。Gate 以 `response.completed` 判定串流成功，從 `response.usage` 讀取用量，不逐段累加。若收到 `response.failed` 或 `response.incomplete`，則分別記為 `error` 或 `incomplete`。HTTP 429 不發布用量事件。

### OpenAI 用量如何對應 Gate

一般 JSON 從 `usage` 讀取，成功 SSE 從完成事件的 `response.usage` 讀取。下表右欄相對於 CloudEvent 的 `data`，依 [ProviderUsageMapper](../src/main/java/io/github/samzhu/gate/util/ProviderUsageMapper.java) 與 [UsageDataSanitizer](../src/main/java/io/github/samzhu/gate/util/UsageDataSanitizer.java) 整理。

| OpenAI 用量欄位 | 範例 | Gate 事件欄位 |
| --- | ---: | --- |
| `input_tokens` | 24 | `input_tokens` |
| `input_tokens_details.cached_tokens` | 0 | `cache_read_tokens`，已含於輸入 |
| `output_tokens` | 9 | `output_tokens` |
| `output_tokens_details.reasoning_tokens` | 8 | `reasoning_tokens`，已含於輸出 |
| `total_tokens` | 33 | `raw_usage.total_tokens`，沒有另設共用總數欄位 |
| `input_tokens_details.cache_write_tokens` | 未提供 | 若上游提供數值，保留於 `raw_usage.input_tokens_details.cache_write_tokens`，目前未映射至 `cache_creation_tokens` |

此例總共 24 + 9 = 33 tokens。不要再加 8 個[推理 tokens](https://developers.openai.com/api/docs/guides/reasoning)，也不要重複加上[快取讀取量](https://developers.openai.com/api/docs/guides/prompt-caching)。未提供的數字保持未知，與明確回報 0 有別。`raw_usage` 只保留過濾後的用量。完整事件格式見[用量追蹤設計](FEATURE-USAGE-TRACKING.md)。

### 工具呼叫如何變成下一次輸入

依 [OpenAI 工具呼叫指南](https://developers.openai.com/api/docs/guides/function-calling)，`input` 也能是一組項目。以下兩段是不同輪次的項目節錄，僅示範如何配對。第一輪的 `output` 包含工具名稱和 JSON 字串參數。

```json
{"type":"function_call","call_id":"call_example","name":"read_file","arguments":"{\"path\":\"probe.txt\"}"}
```

用戶端執行工具，第二輪重送必要歷史與先前的工具呼叫，並把結果加入 `input`。配對使用同一個 `call_id`。Gate 不執行工具。

```json
{"type":"function_call_output","call_id":"call_example","output":"OK"}
```

[Codex CLI 實測紀錄](codex-cli-2026-12-27.json)中，第一輪輸入 7,498、輸出 95，第二輪輸入 7,644、輸出 11。兩輪都有自己的上下文和用量事件。合計輸入 15,142、輸出 106，共 15,248 tokens。這是兩次 API 呼叫的用量，不能只用最後顯示的字數估算。

可用下列指令透過本機模擬上游重跑 [OpenAI 整合測試](../src/test/java/io/github/samzhu/gate/GatewayIntegrationTests.java)，檢查 JSON、SSE、用量、429 與重新導向，無須真實 OpenAI 金鑰。

```bash
./gradlew test --tests '*GatewayIntegrationTests.openAi*'
```

## 官方契約

- [Gateway 相容性](https://learn.chatgpt.com/docs/enterprise/gateway-compatibility)與[組織導入指南](https://learn.chatgpt.com/docs/enterprise/roll-out-a-gateway)要求 Responses API、即時 SSE、歷史輸入重播、工具呼叫與結果配對。HTTP 模式可重播 input，選用增量傳輸或 WebSocket 後才另外驗證 previous_response_id。
- [自訂供應者與驗證](https://learn.chatgpt.com/docs/enterprise/connect-to-a-gateway)說明桌面版與 CLI 的設定。若名稱與內建模型一致，可先不用自訂目錄。自訂別名需要正確的模型能力與指令，單純回傳模型 ID 清單不夠。
- [Responses API](https://developers.openai.com/api/reference/resources/responses/methods/create)與[串流事件](https://developers.openai.com/api/docs/guides/streaming-responses)定義請求和結束狀態。僅收到文字或 response.output_text.done 不足以判定成功。
- [API 驗證](https://developers.openai.com/api/reference/overview)與[資料控管](https://developers.openai.com/api/docs/guides/your-data)分別處理金鑰及資料保留。集中金鑰仍會讓程式碼、提示與工具輸出經過 Gate 及 OpenAI。`store=false` 不等於零資料保留。

## 建議先驗證的連線方式

以下設定適用於已啟用 OpenAI 路由的 Gate。請把欄位合併至現有 `~/.codex/config.toml`，頂層選項放在第一個表格前。測試使用 `gpt-5.4` 作為協定樣本，實際模型須依專案權限和組織核准清單決定。

```toml
model_provider = "gate"
model = "gpt-5.4"
web_search = "disabled"

[model_providers.gate]
name = "Gate"
base_url = "https://gate.example.com/v1"
wire_api = "responses"
requires_openai_auth = false
supports_websockets = false
env_key = "GATE_ACCESS_TOKEN"
```

`GATE_ACCESS_TOKEN` 只放短效 Gate 權杖的原始值，不含 Bearer 前綴。不要把權杖寫進 TOML、版本控制、命令歷史或日誌。環境變數可能被子程序繼承，適合隔離驗收。桌面版可在 Settings 的 Model Providers 新增 Gateway，填入相同 Base URL 與變數名稱，切換後建立新對話。桌面程序不一定繼承終端機的環境。

### 正式登入候選方案

[Codex 原生 Gateway OAuth](https://learn.chatgpt.com/docs/enterprise/connect-to-a-gateway?gateway-auth=oauth)支援公開用戶端與授權碼 PKCE。CLI 0.166.0 起，僅使用 Gateway OAuth 時預設送出 Bearer。若身份服務能簽發相符權杖，建議移除上例的 `env_key`，保留 `requires_openai_auth = false`，再加入以下區塊。不要同時設定靜態 Authorization。

```toml
[model_providers.gate.gateway_oauth]
authorization_url = "https://issuer.example.com/oauth2/authorize"
token_url = "https://issuer.example.com/oauth2/token"
client_id = "PUBLIC_CLIENT_ID"
redirect_port = 43127
```

以上 URL 都是占位值。固定埠範例須註冊 `http://127.0.0.1:43127/callback`。依發行方合約配置 scopes、resource 及續期權限。不得把 client secret 放在桌面版或 CLI。若無法註冊回呼，可評估[憑證指令](https://learn.chatgpt.com/docs/config-file/config-reference)由 gate-cli 提供短效權杖。現有 Claude Code 的設定寫入流程不會自動配置 Codex。

Gate 目前只允許一個預期 audience。若共用現有公開 client，必須確認新增 Codex 回呼獲准，且簽發的 Access Token 有 `at+jwt` 或 `application/at+jwt`、有效 exp 與符合 Gate 的 aud。若 Codex 使用獨立 client 且發行方以 client ID 當 aud，現有驗證將回 401。應先決定是否改採共用資源 audience 或按路由分開驗證。不得為此接受 ID Token 或關閉用途檢查。配置可信 issuer，並先定義可使用 OpenAI 的身分與權限。若需按人計費，應明定缺少 sub 時如何處理。

## Gate 目前行為與限制

| 範圍 | Gate 行為 |
| --- | --- |
| 路由 | `POST /v1/responses` 只在獨立 `openai.api.api-key` 有值時註冊。路徑固定，不提供通用 `/v1/**` 代理。 |
| 身分與憑證 | 一般啟動時需要 Gate Access Token。只有[本機測試入口](../README.md)能明確允許匿名請求。Gate 丟棄用戶端 Authorization、Cookie、API key、project 與 organization 標頭，並用伺服器端 OpenAI key 建立上游 Authorization。 |
| 上游端點 | `openai.api.base-url` 是部署端設定。用戶端無法更改目的地。JDK `HttpClient` 使用 `Redirect.NEVER`，並沿用 JDK 預設 ProxySelector。上游 3xx 不會把 Authorization 轉送到另一個主機。 |
| JSON 與 SSE | JSON 保留上游狀態與本文。成功 SSE 保留上游狀態與 `text/event-stream`，並逐事件轉送。上游提供 `x-request-id` 時，Gate 也會在 SSE response header 與用量事件 `request_id` 中保留相同值；缺少時不合成。`event:` 缺少時讀取 `data.type`。completed、failed、incomplete 與無終止事件各產生一筆結果。非 2xx 保留狀態、`Retry-After`、`x-request-id` 與錯誤本文。 |
| 用量 | Gate 發布 `io.github.samzhu.gate.usage` 到 `llm-gateway-usage`。`raw_usage` 僅含經安全過濾的 usage 子樹。缺少 usage 不補零。 |
| 429 | 最終 429 只記安全日誌，不發布事件。Anthropic 保留既有重試，重試成功只發布一筆正常事件。OpenAI 沒有新增 HTTP 狀態重試。 |

預設驗收使用本機 JWKS、模擬上游與 test binder。下方的選用驗收會呼叫真實 OpenAI API 並產生費用。

## 實驗與下一步驗收

### LIVE27 真實 OpenAI 驗收

此 opt-in 測試從 Gate 的隨機 loopback port 發出兩次請求，一次 JSON、一次 SSE。兩次都使用相同的短合成輸入、`store=false` 和 `max_output_tokens=32`。測試只把 Gate JWT 放在用戶端請求；OpenAI key 由測試 JVM 從一次性 FIFO 讀取。測試固定連到 `https://api.openai.com/v1/responses`，Gate 綁定 `127.0.0.1`，並使用 `Redirect.NEVER`。只有 JDK 預設 ProxySelector 判定 OpenAI URI 為 direct 時，測試才會送出請求。

2026-12-27 查核 OpenAI 官方文件。Responses create 參考列出 `store`、`stream` 與 `max_output_tokens` 參數。SSE 指南說明 HTTP streaming 使用 server-sent events，並要求收到 `response.completed` 才把文字視為完成。GPT-4.1 mini 頁列出 Responses endpoint 和 streaming 支援。OpenAI deprecation schedule 標示 `gpt-4.1-mini` 將於 2027-01-14 關閉。官方標準價目表目前列每百萬 token 輸入 `$0.40`、輸出 `$1.60`、快取輸入 `$0.10`。模型可用狀態與實際價格以執行時帳戶和官方價目為準。

官方參考：[Responses create](https://developers.openai.com/api/reference/resources/responses/methods/create)、[Responses SSE 指南](https://developers.openai.com/api/docs/guides/streaming-responses)、[GPT-4.1 mini](https://developers.openai.com/api/docs/models/gpt-4.1-mini)、[API deprecation schedule](https://developers.openai.com/api/docs/deprecations)、[API 價目表](https://developers.openai.com/api/docs/pricing)。

### SSE request ID 契約

Gate 只在 OpenAI 上游提供 `x-request-id` 時轉送該值。成功 SSE 保留上游狀態和 `text/event-stream`，並在第一個事件開始前設定 `x-request-id`。用量事件的 `request_id` 使用同一個上游值。沒有上游 request ID 時，Gate 不建立替代值。

2026-12-27 查核 Spring Framework 7.1.1 `ServerResponse` 官方 API。SSE 由 `ServerResponse.sse` 建立，`writeTo` 接收 servlet request、response 與 context。`ServerResponse.from` 建立的 builder 複製狀態和標頭，不複製 response body。Gate 因此包裝原 SSE response，在 servlet response 寫入前加入 `x-request-id`，再以相同 context 呼叫原 response 的 `writeTo`。這保留 Spring SSE writer 的事件時序與原狀態。

官方參考：[ServerResponse 7.1.1 API](https://docs.spring.io/spring-framework/docs/7.1.1/javadoc-api/org/springframework/web/servlet/function/ServerResponse.html)、[JDK 25 HttpClient.Builder](https://docs.oracle.com/en/java/javase/25/docs/api/java.net.http/java/net/http/HttpClient.Builder.html)。Gate 的 OpenAI `HttpClient` 沿用 JDK 預設代理選擇。LIVE27 測試在建立本機服務前只檢查 OpenAI URI 的預設 `ProxySelector` 是否回報 direct；若選到代理，測試會停止，不修改 JVM 全域設定。

測試類別是 [`Live27OpenAiAcceptanceTests`](../src/test/java/io/github/samzhu/gate/Live27OpenAiAcceptanceTests.java)。未設定 `GATE_LIVE27_KEY_FIFO` 時，JUnit 會略過它。先啟動測試，再由操作者向 FIFO 寫入一行並關閉 writer。測試 JVM 的 FIFO reader 會等到 writer 關閉才完成讀取；沒有人寫入或 writer 沒有關閉時，測試會等待。命令只傳 FIFO 路徑給測試 JVM，不把 key 放進參數、環境變數、測試本文或報告。

```bash
GATE_LIVE27_KEY_FIFO="<私有 FIFO 的絕對路徑>" ./gradlew test --tests io.github.samzhu.gate.Live27OpenAiAcceptanceTests --rerun --no-build-cache --no-daemon
```

測試會先確認預設 ProxySelector 對 OpenAI URI 選擇 direct，再發出請求。若環境代理規則選到代理，測試會在任何 OpenAI 請求前失敗。輸出摘要只列模式、狀態、token 數和事件數；沒有回報的 token 明細列為 `unknown`。測試以 boolean 檢查 response header、CloudEvent header、事件資料和捕獲輸出不含 key、JWT、合成提示或答案。上游回應失敗時，測試不輸出上游本文或標頭。上述兩個案例從 HTTP 用戶端直接呼叫 Gate。下節另啟動真正的 Codex CLI。

### 真實 Codex CLI 工具往返驗收

2026-12-27。依[官方非互動模式](https://developers.openai.com/codex/noninteractive/)及[設定參考](https://developers.openai.com/codex/config-reference/)使用 `codex exec --ephemeral --json` 和自訂 provider。用獨立 HOME、CODEX_HOME 和唯讀工作目錄，讓 CLI 只取得測試 JWT。由 Gate 使用上節的 FIFO 讀取金鑰。正式 Auth 不在這次驗收範圍。

驗收時讓模型透過一次工具呼叫讀出臨時檔案中的隨機值。記錄兩次 Gate 入口請求的協定欄位、CLI 工具結果、最終回答和對應的用量，排除指令上下文、憑證和完整本文。只接受測試建立的合成值。成功條件為回覆與檔案相符、第二次請求含工具結果、兩次請求各有一筆可關聯的用量事件。

#### 2026-12-27 實測結果

Codex CLI 0.180.0 透過本機 Gate 呼叫 OpenAI 的 `gpt-5.4-mini`。參見[本輪去識別化請求與回覆紀錄](codex-cli-2026-12-27.json)。這是從測試報告抽取的欄位摘要，省略完整對話、系統指令和識別碼。

使用者輸入為 `Run cat probe.txt exactly once. Reply only with the file contents, no formatting.`。CLI 的 `command_execution` 讀到 `GATE_f5e20955`，最終 `agent_message` 回覆相同字串。

| 輪次 | POST /v1/responses 的 input | 回覆 | 輸入 tokens | 輸出 tokens | 用量事件 |
| --- | --- | --- | ---: | ---: | ---: |
| 1 | 不含工具結果 | HTTP 200 SSE，CLI 執行讀檔 | 7,498 | 95 | 1 |
| 2 | 含 function_call_output | HTTP 200 SSE，CLI 回覆檔案內容 | 7,644 | 11 | 1 |

兩次請求皆為 `stream=true`、`store=false`。每輪回覆的 `x-request-id` 與事件 `request_id` 相符，共用計數和 `raw_usage` 一致。整次操作合計輸入 15,142、輸出 106 tokens，兩輪皆含 CLI 送出的上下文。此處驗到 Spring Cloud Stream test binder，不含正式訊息系統或 Ledger。

#### 重跑 CLI 驗收

需安裝 Codex CLI 和 JDK 25。依上節準備私有 FIFO，分開啟動讀取端及寫入端。只執行下列測試，避免同時觸發其他付費案例。CLI 在獨立目錄執行，不改個人設定。從程式啟動 CLI 時必須關閉子程序的標準輸入，否則 0.180.0 會等待額外內容。

```bash
GATE_CODEX_CLI=true GATE_LIVE27_KEY_FIFO="<私有 FIFO 的絕對路徑>" \
  ./gradlew test --tests '*Live27OpenAiAcceptanceTests.codexCliToolRoundTrip' \
  --rerun --no-build-cache --no-daemon
```

在 `build/test-results/test/TEST-io.github.samzhu.gate.Live27OpenAiAcceptanceTests.xml` 查閱以 `CODEX ` 開頭的摘要。每次的隨機字串和用量可不同。第一次啟動測試時 CLI 曾停在等待標準輸入，關閉輸入後才開始上述兩次請求。

### 先前的模擬實驗

本機 `codex --version` 為 0.180.0。建立臨時 HOME 與 CODEX_HOME，只傳入測試用 GATE_ACCESS_TOKEN，不載入個人憑證。以兩個回環 HTTP 伺服器模擬代理及上游，限制工具只執行無副作用的 printf。執行以下命令。

```bash
codex exec --ephemeral --skip-git-repo-check --sandbox read-only 'Run printf GATE_TOOL_OK once, then reply LOCAL_GATE_OK'
```

CLI 發出兩次 POST /v1/responses，兩次皆為 stream=true、store=false。兩跳驗證 Authorization 不同、本文逐位元組相同。第一輪返回 function_call，第二輪 input 包含相符的 call_id 與 function_call_output，最終輸出 LOCAL_GATE_OK，退出碼 0。未使用付費模型。此次未觀察到其他必要端點，不能據此推論所有功能都只需此路由。

- [x] 以 Gate HTTP 入口、本機 JWKS、模擬上游及 test binder 驗證身分、兩家 provider、用量欄位與敏感資料遮蔽。
- [x] 以模擬上游暫停測試首筆 SSE 到達時間，驗證 OpenAI 終止狀態、缺少終止事件、429 與 redirect。
- [ ] 用同一套案例驗收 JVM 與原生映像。另跑桌面版登入、續期與 CLI 新工作階段。以實際模型驗證長對話壓縮及工具支援後，再決定是否開啟額外路由、網路搜尋或 WebSocket。

未驗範圍包括實際桌面版和正式登入。查詢 [OmniHubs 開發環境公開設定](https://auth-dev.omnihubs.cloud/.well-known/openid-configuration) 回 403，未確認當前端點、用戶端註冊與簽發格式。
