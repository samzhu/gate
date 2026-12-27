# Gate 與 Ledger 多供應商用量計畫

查核日期為 2026-12-25。本文以 Gate 現有實作、[用量追蹤提案](FEATURE-USAGE-TRACKING.md#跨供應商用量事件提案)、[Codex Gateway 研究](CODEX-GATEWAY.md)及下列官方參考文件為依據。

## 使用情境與驗收

Gate 使用者以 Access Token 傳送 Anthropic Messages 請求或 Codex Responses 請求。Gate 驗證身分，只連線到程式設定的供應商端點，使用伺服器端供應商金鑰，並原樣轉送 JSON 或 SSE。每個上游回應發布一筆用量事件。Ledger 依供應商與模型彙總共用用量，保留供應商明細，且不把快取或推理明細重複加進共用總量。

以 Gate HTTP 入口、本機 JWKS、模擬上游 HTTP 伺服器及 Spring Cloud Stream test binder 驗收。涵蓋兩家供應商、JSON、SSE、缺少用量、明確的零值、累計用量、串流中斷、上游錯誤、快取、推理、憑證遮蔽及對話內容排除。測試 binder 必須輸出兩家合成成功事件至 `/tmp/gate-usage-<隨機值>/`，供 Ledger 驗收。

## 決策

- Gate 只發布一種 CloudEvents binary mode 格式，type 為 `io.github.samzhu.gate.usage`。既有 `usageEvent-out-0` binding 與 `llm-gateway-usage` destination 沿用。歷史資料不刪除、不回填。
- `data` 保留 `user_id`、`event_time`、`model`、`stream`、`status`、`latency_ms`、`trace_id`、`key_alias`、`error_type`、`stop_reason`。新增 `provider`、`response_id`、`request_id`、`input_tokens`、`output_tokens`、`cache_read_tokens`、`cache_creation_tokens`、`reasoning_tokens`、`raw_usage`。
- 供應商由 Gate 選定的路由決定。`response_id` 與 `request_id` 分別記錄上游 response ID 和 request ID。未知用量省略或為 null，不補成零。
- Anthropic 共用輸入是 `input_tokens`、`cache_creation_input_tokens` 與 `cache_read_input_tokens` 三者都已知時的總和。共用輸出取最後一次累計回報。明細保留在 `raw_usage`。串流 `message_start` 和最後一筆帶用量的 `message_delta` 各保留一份，不逐筆相加。
- OpenAI 共用輸入與輸出直接取 `usage.input_tokens` 與 `usage.output_tokens`。快取讀取取 `input_tokens_details.cached_tokens`，推理取 `output_tokens_details.reasoning_tokens`。明細不加回共用總量。
- OpenAI 只用獨立的伺服器端 key 設定啟用 `/v1/responses`。上游固定為 OpenAI Responses endpoint。用戶端不能指定目的地。
- 兩條路由只接受 Gate Access Token。Gate 不轉送用戶端 Authorization、Cookie、供應商金鑰、OpenAI project 或 organization 標頭。OpenAI key 不回退使用 Anthropic key。
- SSE 逐事件即時轉送。完成狀態依供應商終止事件判定。中斷時保留已觀察用量並標記未完成，不附加第二份 JSON 回應。
- 429 最終回應只記繁中安全日誌，不發布用量事件。Anthropic 保留既有重試。重試後成功只發布一筆成功用量事件。OpenAI 不新增 HTTP 狀態重試。
- Java 25 `HttpClient.send` 的呼叫端只取得最終 response 或 exception，沒有每次內部連線重試的回呼。JDK 文件列出連線失敗自動重試設定，並指出非冪等方法重試預設關閉。Gate 測試能核對 HTTP 429 的回應次數，不能把 JDK 內部連線重試誤稱為應用層重試。
- `raw_usage` 只含供應商 usage 節點。不得存入提示、回應、工具參數、憑證、任意請求 metadata 或其他 response 欄位。
- Ledger 由另一位維護者處理。Ledger 需新增此單一事件格式的消費與保存、保留 `raw_usage`，並避免重複計算明細。Gate 只提供合成 binder 訊息供驗收。

## 執行順序

1. 將現有用量資料模型改成單一多供應商格式。保留 binding 與 destination，更新 CloudEvent type，移除版本切換和第二通道。
2. 更新 Anthropic Messages JSON 與 SSE 用量映射。缺值維持未知，串流輸出採最後一次累計值。
3. 加入獨立 OpenAI 設定、固定 Responses 端點、JSON 與 SSE 轉送、用量映射及僅以 OpenAI key 設定控制的路由。
4. 更新用量文件、Codex Gateway 文件、設定範例及 README。說明 Ledger 消費格式與驗收事件位置。
5. 執行相關 HTTP 整合測試、`./gradlew check`、`./gradlew processAot` 及 README 映像驗收。從實際 test binder 取出兩家成功事件，檢查 CloudEvents headers、data、`raw_usage` 和機敏欄位後寫入隨機暫存目錄。

## 驗收案例

- Anthropic 未快取 2,000、建立 1,000、讀取 12,000 時，共用輸入是 15,000，輸出用量沿用上游最後累計值。raw usage 保存三個上游欄位。
- OpenAI 輸入 15,000、輸出 800、快取 12,000、推理 300 時，共用總量仍是 15,000 與 800。raw usage 保存巢狀 usage 物件。
- 缺少用量不輸出數字。明確回報的零值保留為零。Anthropic 串流輸出 200 後回報 800 時只記 800。
- 先讓上游送出第一個 SSE 事件並暫停，確認 Gate 用戶端已收到後才讓上游完成。中斷只發布一筆事件，且不加入尚未觀察的用量。
- 未設定 OpenAI key 時 `/v1/responses` 不註冊。設定 key 後只將請求送到設定的固定上游，並以伺服器端 key 取代用戶端憑證。
- 驗證錯誤、429、5xx、缺值、串流斷線、事件數與 test binder 實際輸出。合成事件不能含對話文字或任何憑證值。
- Anthropic 最終 429 只記日誌且不發事件。429 後重試成功時只發一筆正常用量事件。count_tokens 的 429 也不發布事件。

## 官方契約與 Gate 決定

- OpenAI 建立 Responses 的路徑與請求欄位見[建立模型回應](https://developers.openai.com/api/reference/resources/responses/methods/create)。SSE 事件見[串流 API 回應](https://developers.openai.com/api/docs/guides/streaming-responses)。
- Anthropic SSE 的 `message_delta.usage` 是累計數值，見[串流 Messages](https://platform.claude.com/docs/en/build-with-claude/streaming)。
- Spring Framework 7 的同步 REST client 契約見[REST Clients](https://docs.spring.io/spring-framework/reference/7.0/integration/rest-clients.html)。文件描述 `RestClient` 為同步 client，Gate 仍須以實際 HTTP 測試證明 SSE 在上游完成前已送達。
- Java 25 redirect policy 與 JDK HTTP client 連線重試設定見[HttpClient.Redirect](https://docs.oracle.com/en/java/javase/25/docs/api/java.net.http/java/net/http/HttpClient.Redirect.html)及[java.net.http 模組說明](https://docs.oracle.com/en/java/javase/25/docs/api/java.net.http/module-summary.html)。OpenAI handler 設為 `Redirect.NEVER`。`send` 不提供內部每次嘗試的應用層 callback。
- 共同欄位、未知值規則、`raw_usage` 範圍、隔離責任與 OpenAI 路由設定方式屬 Gate 決定。
