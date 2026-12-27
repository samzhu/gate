# Gate 升級至 Spring Boot 4.2.1

2026-12-23 查核。基準提交 `f5226ce` 的建置使用 Boot 3.5.8，原有的 `./gradlew check` 通過，但只有環境載入測試。2025-12-04 的降版紀錄保留在 Git 歷史，當時比較的 4.0.0 版本為 `2bc759e`。

## 升級範圍

以帶有 JWT 的 `POST /v1/messages` 為例，用戶端要求 `{"stream":true}` 時，必須能在上游暫停期間先收到第一筆事件。串流結束後，Gate 將用量送到 `llm-gateway-usage`。本次保留 Web MVC、兩種回應格式、CloudEvents 契約與現有的 RabbitMQ、Pub/Sub 和 Secret Manager 整合。開發環境仍由 Compose 啟動 Grafana LGTM 和 RabbitMQ。

| 項目 | 版本與調整 |
| --- | --- |
| 建置 | JDK 25、[Gradle Wrapper 9.9.4](https://docs.gradle.org/9.9.4/userguide/gradle_wrapper.html)、[Boot Gradle Plugin 4.2.1](https://docs.spring.io/spring-boot/4.2.1/gradle-plugin/index.html)、Native Build Tools 1.1.21、[CycloneDX 3.6.1](https://plugins.gradle.org/plugin/org.cyclonedx.bom/3.6.1) |
| Web | Spring Framework 7.1.1、[Gateway Server Web MVC](https://docs.spring.io/spring-cloud-gateway/reference/spring-cloud-gateway-server-webmvc.html) 5.1.1。改用 `HttpHeaders.headerNames()` 與 `spring.http.clients.*`，保留 10 秒連線與 600 秒讀取逾時 |
| JSON 與健康檢查 | [Boot 4 遷移指南](https://github.com/spring-projects/spring-boot/wiki/Spring-Boot-4.0-Migration-Guide)所述的模組調整。Jackson Databind 3.1.9 使用 `tools.jackson.databind`，註解沿用 `com.fasterxml.jackson.annotation`。健康檢查改用 `org.springframework.boot.health.contributor` |
| 訊息 | 先匯入 [GCP 9.0.0](https://googlecloudplatform.github.io/spring-cloud-gcp/9.0.0/reference/html/index.html)，再匯入 Spring Cloud 2026.0.1，讓 [Cloud Stream](https://docs.spring.io/spring-cloud-stream/reference/) 統一使用 5.1.1 |

## 為何另外匯入 OpenTelemetry BOM

直接使用模板的 BOM 順序時，未登入的 `POST /v1/messages/count_tokens` 預期收到 401，實際收到 500。JSON 和串流請求也都在進入路由前失敗。追蹤取樣器找不到 `io.opentelemetry.api.impl.Base16EncodingUtils`。

[GCP 9.0.0 BOM](https://repo.maven.apache.org/maven2/com/google/cloud/spring-cloud-gcp-dependencies/9.0.0/spring-cloud-gcp-dependencies-9.0.0.pom) 指定 API 1.62.0，[Boot 4.2.1 BOM](https://repo.maven.apache.org/maven2/org/springframework/boot/spring-boot-dependencies/4.2.1/spring-boot-dependencies-4.2.1.pom) 使用 SDK 1.68.0。以隔離副本交換 GCP 與 Cloud BOM 的順序，兩次解析的 API 均為 1.62.0、SDK 均為 1.68.0。最後匯入 OpenTelemetry BOM 1.68.0 使兩者一致。下次升級 Boot 或 GCP 時，重新核對下列指令的結果與 HTTP 測試，再決定是否移除此覆寫。

Boot 的 `OtlpProperties.resolveEndpoint` 直接使用各訊號指定的網址。GCP 由設定檔補上各訊號路徑，部署只需提供 Collector 根網址，詳見[可觀測性設定](OBSERVABILITY.md)。

## Stream Source 0.8.0 評估

**先不加入。** [實驗專案概述](https://github.com/spring-projects-experimental/stream-source#overview)與 [0.8.0 原始碼](https://repo.maven.apache.org/maven2/io/spring/streamsource/stream-source/0.8.0/stream-source-0.8.0-sources.jar)提供的 `Source` 可逐筆阻塞讀取並關閉資源，`Exchange` 可在生產者與消費者之間傳遞資料，另有 JDK Flow 轉接器。

### 適用位置與實測

適用位置是 `StreamingProxyHandler.processStreamResponse` 讀取 Anthropic 成功回應的區段。保留 `RestClient.exchange` 取得狀態碼與 request-id。用 `ServerSentEventSource<String>` 讀取事件，將資料交給 `SseParser.parse` 與 `TokenExtractor`，再透過 `ServerResponse.sse` 寫回。保留原始字串可轉送用量模型不認識的欄位。路由、JWT、非串流處理器與 `StreamBridge` 無須更換。

[Spring 官方說明](https://spring.io/blog/2026/12/01/stream-source-announcement/)將 RestClient 的 SSE 支援列為獨立實驗。核心 0.8.0 沒有 SSE 解碼器。隔離副本使用 Maven Central 的核心 JAR 與 [Spring 擴充的 ServerSentEventSource 原始碼](https://github.com/spring-projects-experimental/stream-source-spring-extensions/blob/cc28f3330c809deab42a56eb9aa329eb17495eb0/src/main/java/org/springframework/experimental/streamsource/web/client/support/ServerSentEventSource.java)。[該提交](https://github.com/spring-projects-experimental/stream-source-spring-extensions/blob/cc28f3330c809deab42a56eb9aa329eb17495eb0/build.gradle)指定核心 0.8.0，擴充自身為 0.8.0-SNAPSHOT。查核時主分支 `73afe1b` 已改依賴 0.9.0-SNAPSHOT，兩版解碼器檔案相同。沒有把快照、第三方原始碼或實驗改動放進 Gate。

以 `GatewayIntegrationTests.forwardsFirstEventBeforeUpstreamFinishes` 為基礎，逐案改變第一個事件的編碼。模擬上游送出後暫停最多 3 秒，等用戶端確認名稱與重組後 JSON 才送出 `message_delta`。成功案例另核對只收到一筆用量事件，輸入 7、輸出 3。以 [WHATWG 事件串流規格](https://html.spec.whatwg.org/multipage/server-sent-events.html#event-stream-interpretation)判讀。

| 上游送出的內容 | 修正前的 Gate | 核心加 SSE 擴充原型 |
| --- | --- | --- |
| 一般的 `data: {...}` | 通過 | 通過 |
| 第 30 個 ASCII 位元組後 flush，間隔 30 ms 再送餘下資料 | 通過 | 通過 |
| `data:{...}` 冒號後沒有空格 | 漏送首筆事件 | 通過 |
| JSON 在逗號後分成兩個 `data:` 欄位 | 第二個欄位前綴混入 JSON，解析失敗 | 通過 |
| 串流開頭有 UTF-8 BOM | 第一筆遺失事件名稱 | 通過 |

修正前的 `extractData` 只接受含空格的前綴，且在多行串接後才移除第一個前綴。這些問題也可以在 Gate 內逐行解析修正，無須引入佇列。只有需要分離讀寫時才考慮 `Exchange`，屆時還需限制容量、處理取消與未送出的事件。

**斷線限制**　用戶端讀到第一筆 ping 後關閉回應，上游每 30 ms 嘗試送出約 4 KiB，共 100 次。兩版 Gate 都記錄到用戶端斷線，但 4 秒內模擬上游均未觀察到寫入失敗。這個測試無法證明取消能即時傳到上游，也沒有測量吞吐量或記憶體。核心 `AbstractSource.receiveNext` 會在 DEBUG 層級記錄收到的項目，導入前須確認日誌不含對話內容。

### 驗收後的決定

保留 Web MVC 與原有轉送迴圈。當 `POST /v1/messages` 使用 `stream: true`，上游可能送出 `data:{"type":"ping"}`。舊版因缺少空格而漏送整筆事件。Gate 改為只在串流開頭略過 UTF-8 BOM，每行移除欄位名稱與至多一個空格，再用換行接合各筆 `data`。空行才送出完整事件，註解與未完成的尾端事件不送出。使用原始資料轉送，統計解析失敗仍保留訊息。驗收沿用上表，不加入實驗套件或修改取消策略。

當上游連續回傳 429 且未指定 `Retry-After`，保留 Apache HttpClient 5.6.5 的一次自動重試。兩次 POST 應使用相同金鑰、本文與 Anthropic 標頭。JSON 請求只回傳一次 429，串流沿用 HTTP 200 與一筆 SSE 錯誤資料。訊息請求只發布一筆錯誤事件，計算 Token 不發布。

## 原生映像的 SSE 驗收

2026-12-23 以 Linux arm64 原生映像、`local` profile、測試 JWKS、模擬上游與隔離的 RabbitMQ 驗證。用戶端呼叫 `POST /v1/messages` 並傳入 `{"stream":true}`。上游送出第一筆事件後等用戶端確認，再送第二筆。只比對完整回應會漏掉延遲。

| 環境 | 模擬上游觀察到的用戶端 | 首筆 SSE |
| --- | --- | --- |
| JVM 整合測試 | Apache HttpClient 5.6.5 | 上游暫停期間抵達 |
| 原生映像自動選用 HTTP 實作 | ReactorNetty/1.4.1 | 等到上游 7 秒逾時並送出後續資料才抵達 |
| 同一映像指定 `spring.http.clients.imperative.factory=http-components` | Apache HttpClient | 上游暫停期間抵達 |

Gate 在共用設定指定 Apache HttpClient，並直接宣告 `httpclient5` 執行期依賴。版本由 Boot 管理。移除 RabbitMQ binder 時仍須提供此 HTTP 實作。更換用戶端前須重跑首筆 SSE 與 429 重試驗收。

使用 Docker 重新建置並測試本機映像。請使用可信任的本機標籤。測試會啟動 Gate、RabbitMQ 與 Testcontainers 連接埠轉送服務，無須提供正式憑證。

```bash
./gradlew bootBuildImage --imageName=gate:local
./gradlew test -PgateImage=gate:local --tests '*GatewayImageTests'
```

[GatewayImageTests](../src/test/java/io/github/samzhu/gate/GatewayImageTests.java) 只有指定映像時才會執行。用戶端必須先讀完首筆事件，上游才會送出第二筆。若 6 秒內未收到確認，上游直接結束，測試會因缺少第二筆而失敗。

## 驗收範圍

執行 `./gradlew test` 會一併執行 [GatewayIntegrationTests](../src/test/java/io/github/samzhu/gate/GatewayIntegrationTests.java)。測試使用隨機連接埠，啟動本機 JWKS 與模擬上游。JWT 由測試臨時簽發並交由正式的 Spring Security 驗證，用量事件由測試通道接收。缺少金鑰、通道拒收與發布例外由測試注入。

| 情境 | 用戶端與上游應觀察到的結果 |
| --- | --- |
| 無登入、憑證格式錯誤、尚未生效、過期或簽章不符 | 401 與 Bearer 驗證提示。上游呼叫和用量事件均為零 |
| [OmniHubs 樣本與使用者歸屬](FEATURE-USAGE-TRACKING.md#omnihubs-權杖相容性) | 驗證三種權杖樣本及三條路徑的異常 `sub`。要求 Access Token 用途標記。ID Token、無 typ 或 typ=JWT 均回 401 |
| 未設定上游金鑰 | Gate 回傳 500 與 JSON 錯誤，不轉送、不發布 |
| JSON 與計算 Token | 路徑、POST 本文、版本與擴充標頭符合預期，僅轉送選定的上游金鑰。計算 Token 不發布用量 |
| 串流 | 上游暫停時已收到首筆，後續事件依序送達，跨 UTF-8 位元組、無空格、多行和 BOM 都能解析 |
| 429 限流 | 兩次上游請求只產生一份用戶端回應。第二次成功時只記錄成功結果 |
| 上游未回應即關閉連線 | JSON 與計算 Token 路徑回傳 502。用戶端中途關閉 SSE 時，記錄一次 client_disconnected，下一筆請求仍可送達 |
| 用量事件 | 核對 CloudEvents 標頭、時間、追蹤識別碼、金鑰別名與快取用量。通道拒收或拋出例外不改寫回應，Gate 不自行重送事件 |

已知限制：已登入的 GET 請求與測試中的未知路徑目前回傳 500，驗收記錄這個既有結果並確認不轉送。缺少用量時，現有整數欄位無法區分缺值與零，本次不修改消費端契約。斷線測試使用有限的上游資料，未證明閒置連線能立即釋放。

## 驗證

```bash
./gradlew dependencyInsight --dependency io.opentelemetry:opentelemetry-api --configuration runtimeClasspath
./gradlew clean test check javadoc processAot compileAotJava bootJar
./gradlew cyclonedxBom check bootJar
```

### 2026-12-23 本機驗收結果（收緊權杖驗證前）

`./gradlew check` 通過 50 個 Gateway 整合案例與 1 個環境載入案例。另執行 `./gradlew test -PgateImage=gate:local`，共 52 例通過，零失敗、零跳過。修正前的映像缺少第二筆 SSE，重建後在未覆寫 HTTP 用戶端設定的情況下通過同一測試。

本機 Linux arm64 映像 ID 為 `sha256:4f0bfcbd3046bb26cde93353dbd743346fc760b2f0dc571eecfbb3aeb6d16a75`。另以獨立 HTTP 請求和 RabbitMQ 管理 API 查核以下行為，這些手動檢查不計入 52 例。

- 無憑證回 401，未轉送。計數、JSON、SSE 成功各轉送一次，上游沒有收到 Bearer 憑證。
- JSON 與 SSE 成功各產生一筆事件，RabbitMQ 的 `ce-subject` 和本文 `user_id` 都符合測試身分。計數未產生事件。
- 三條路徑持續收到 429 時，上游各收到兩次 POST，用戶端各收到一份結果。RabbitMQ 合計收到兩筆錯誤事件。

仍需在目標環境驗證 OmniHubs、Pub/Sub、Secret Manager、Collector 與 Cloud Run 的實際設定。

### 2026-12-23 Access Token Only 驗收

Gate 與 gate-cli 共用一個 OAuth client ID。驗收契約與登入流程見[權杖用途與受眾](FEATURE-USAGE-TRACKING.md#omnihubs-權杖相容性)。舊版曾放行受信任金鑰簽發的 ID Token，新增用途驗證後也曾放行缺少 `aud` 的 Access Token。兩個案例已分別重現並改驗 401。

`./gradlew check` 通過 54 例。使用本機模擬 OAuth2 服務執行 `./gradlew test -PmockAuth=true --tests '*GatewayIntegrationTests'` 通過 53 例。重建映像後執行 `./gradlew test -PgateImage=gate:local` 通過 55 例，無跳過。三次執行有重複案例。

本機 Linux arm64 映像 ID 為 `sha256:134e368056a5cb88d00d343007c293ec5836ec8fe80e1075d82596a7de2d24d3`。另以本機 JWKS、合成權杖、模擬上游與 RabbitMQ 進行獨立 HTTP 驗收。

- 漏設或設定多個預期 client ID，兩個端點都回 401，上游零次、事件零筆。
- 設定單一 client ID 與 issuer 後，錯誤受眾、錯誤 issuer、無用途標記、一般 JWT、ID Token、缺少 exp 或 token_use 衝突均遭拒。
- 合法 Access Token 能呼叫計數、JSON 與 SSE。首筆事件即時送達，RabbitMQ 的使用者歸屬正確。三條路徑持續 429 時仍只重試一次。

本次未使用正式 OmniHubs 權杖，未驗證實際 Claude Code 工作階段、Cloud Run、Pub/Sub 或 OTLP Collector。
