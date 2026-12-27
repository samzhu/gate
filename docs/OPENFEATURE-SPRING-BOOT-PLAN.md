# Spring Boot 功能開關套件開發與驗收計畫

2026-12-27 · 原始內容是獨立專案提案。本輪已改採 Gate 測試入口的一次性匿名參數，不建立 FILE starter。本文後續的獨立專案規劃仍保留為歷史提案，不能當成 Gate 實作規格。

## Gate 決策變更

使用者遇到的問題是本機驗證代理流程時，每個請求都要準備 JWT。一般 `bootRun`、JAR、映像和正式安全鏈必須維持 JWT 驗證。測試入口的直覺用法是一個一次性命令：

```bash
./gradlew bootTestRun --args='--allow-anonymous=true'
```

`TestGateApplication` 只接受該完整參數恰好一次。它從本次參數移除 `allow-anonymous`，再由測試啟動器設定 Arconia Properties flag，避免使用者配置兩個值。測試安全鏈還要確認 OpenFeature `Client` 將 `test-auth-bypass` 評估為 `true`，並確認 local、dev 或 test profile、伺服器綁定 `127.0.0.1`、請求來源為 loopback、Host 為本機名稱且沒有 `Origin` 或轉送代理標頭。只對三個模型 POST 路徑建立高優先序鏈。其他請求沿用正式安全鏈。

Arconia Properties provider 的 `enabled` 預設是 `true`，因此缺旗標時 Client 評估必須以 `false` 為預設值。設定檔或環境變數直接設旗標，即使 Client 回傳 `true`，也不能取代本次命令列參數。旗標拼錯時不能放行。正式 runtime classpath 不帶 Arconia，測試使用 `testImplementation` 的核心與 Properties provider，不引入會自動處理 profile 的全套 starter。

### 官方保證與 Gate 選擇

| 查核日與版本 | 官方保證及原文 | Gate 選擇與理由 |
| --- | --- | --- |
| 2026-12-27，Arconia Properties provider 1.0.0 | [Properties provider 文件](https://docs.arconia.io/arconia/latest/openfeature/properties-provider/)列出 `arconia.openfeature.flags.<key>.enabled` 預設 `true`，旗標未定義時回傳呼叫端提供的預設值。官方 [1.0.0 原始碼 jar](https://repo.maven.apache.org/maven2/io/arconia/arconia-openfeature-provider-properties/1.0.0/arconia-openfeature-provider-properties-1.0.0-sources.jar) 的 `OnFeatureFlagsConfiguredCondition` 只檢查 flags map 非空；`FlagDefinition.BooleanFlag` 接受綁定後的 enabled 值。 | 只認一次且完整拼寫的 `--allow-anonymous=true`。測試入口將 flag 設為 default property，不覆蓋更高優先序的 `false`。Guard 以預設 `false` 評估精確 key，並要求 Provider `READY`、沒有 `errorCode`、值為 true，避免其他旗標或錯字開啟。 |
| 2026-12-27，Arconia OpenFeature 1.0.0 | [OpenFeature 文件](https://docs.arconia.io/arconia/latest/openfeature/)說明 Arconia 建立 Client 並管理 Provider 啟動與關閉。[1.0.0 核心原始碼 jar](https://repo.maven.apache.org/maven2/io/arconia/arconia-openfeature/1.0.0/arconia-openfeature-1.0.0-sources.jar) 的 `OpenFeatureAutoConfiguration` 建立 isolated API、Client，並在關閉時 shutdown API。 | 只在測試 classpath 引入核心與 Properties provider。`bootRun`、`bootJar` 和正式 runtime classpath 不載入測試旁路。test app 明確載入測試組態，預設 profile 為 `test`、綁定 `127.0.0.1`，並停用 GCP 與 Compose 副作用。 |
| 2026-12-27，Maven Central metadata | [Properties provider metadata](https://repo.maven.apache.org/maven2/io/arconia/arconia-openfeature-provider-properties/maven-metadata.xml) 的 `release` 為 `1.0.0`，`lastUpdated` 為 `20261221155415`。 | 使用 metadata 宣告的 release `1.0.0`，不採預覽版本或全套 starter。 |

查核指令為 `curl -fsSL https://repo.maven.apache.org/maven2/io/arconia/arconia-openfeature-provider-properties/maven-metadata.xml`，並下載該版本 sources jar 直接讀 `FlagDefinition.java`、`OnFeatureFlagsConfiguredCondition.java`、`PropertiesFeatureProviderAutoConfiguration.java` 和 `OpenFeatureAutoConfiguration.java`。官方文件說明通用 provider 行為；本機安全鏈、一次性參數與 profile 限制是 Gate 自訂選擇。

### Gate 驗證紀錄

2026-12-27 以 JDK 25.0.1、Gradle Wrapper 9.9.4 驗證。預設 Gradle 使用者目錄無法建立 wrapper lock，改用 `/private/tmp` 下隔離的 Gradle user home；未申請額外權限。

| 命令或操作 | 結果 |
| --- | --- |
| `./gradlew dependencies --configuration runtimeClasspath` | 成功。輸出沒有 Arconia 或 OpenFeature。 |
| `./gradlew dependencyInsight --dependency arconia-openfeature --configuration testRuntimeClasspath` | 成功。核心與 Properties provider 均選取 `1.0.0`。 |
| `./gradlew test --tests '*TestGateAnonymousIntegrationTests'` | 成功。使用隨機埠、mock upstream 與 TestGateApplication 預設 test binder，驗證三條匿名 POST、兩筆用量事件、無效 Bearer、Origin、Host、轉送標頭、其他路徑和方法，以及綁定位址與 profile 邊界。 |
| `./gradlew bootTestRun --args='--server.port=0'` | 實際啟動為 test profile，日誌顯示匿名功能關閉與 test binder。匿名 `POST /v1/messages` 回 401。 |
| `./gradlew bootTestRun --args='--allow-anonymous=true --server.port=0'` | 實際啟動顯示匿名功能開啟與 test binder。未設定上游金鑰時，匿名 `POST /v1/messages` 到達 Gate handler 並回本地 500「No Anthropic API key configured」。沒有送出模型請求。 |
| `./gradlew check processAot bootJar` | 成功。JUnit XML 合計 72 個測試、3 個略過、0 個失敗、0 個錯誤。正式 AOT 和 boot JAR 未載入 test-only Arconia。 |

開啟模式只驗證無金鑰的本機請求。此結果不證明配置真實金鑰和可連線上游時不會產生費用。兩次 `bootTestRun` 與測試程序均已停止。Native Image、正式環境和真實上游未測。

驗收從隨機埠 HTTP 入口確認匿名未開時 401 且零上游與事件；單次參數開啟後確認無 Bearer 的三種路由成功轉送及用量發布。另確認有效 JWT 保留 `sub`、無效 Bearer 仍遭拒、匿名不能偽造 `user_id`，其他路徑、方法、Host、Origin、非 loopback 與錯誤旗標都不走旁路。啟動日誌須分別說明已關閉或已開啟；開啟時警告匿名僅限本機且重啟不帶參數即可復原。

**建議先用 Arconia 與 OpenFeature Java SDK，將新套件集中在 flagd 檔案設定、自動組態及可重跑的驗收。** 只需要「開發開、正式關、某項測試另開」的應用，今天就能用現成套件。需要「同一個程序不重啟就切換」的應用，才加上檔案模式。沒有可掛載且能可靠更新的檔案時，改評估外部 Provider。不要先建管理平台。

**閱讀路徑**　要先把功能開關用起來，讀 §5 情境 A。要判斷是否值得開專案，讀 §3、§4。負責開發的 agent 從 §1 開始，用 §8 排程、§9 驗收。所有範例的 `openai-responses` 都是示意鍵，現行 Gate 沒有依賴它。

## 1. 給接手 agent 的任務書

> 在獨立儲存庫，讓一個 Boot 4.2.1 應用只接一次 OpenFeature `Client`，此後能從環境設定、測試資料或受控外部檔案改變行為。先重現第 4 節，寫下現成方案缺少什麼。以同一個 HTTP 入口、同一份輸入證明：不同環境可有不同值、測試互不污染、執行中切換不用改碼、壞設定可診斷、已開始的 SSE 不因切換而中斷。保留 SDK 的型別、原因、錯誤與生命週期。依第 8 節逐批開發，提交第 9 節的原始證據索引。不要修改 Gate 或 Ledger，不要用真實金鑰或付費 API，不做外部發布。

先回答四個交接問題。

| 問題 | 交付要求 |
| --- | --- |
| 專業實作還應多做什麼？ | 先嘗試刪掉自研部分。比較現成 starter、直接組裝與新模組。刻意製造錯誤、舊資料、併發與關機，量出「更新被採用」和「服務仍健康」的差異。 |
| 從哪些原始材料開始？ | 固定標籤的規範原文、Gherkin、SDK 與 Provider 的 sources JAR、Boot 真正解析出的依賴、條件評估報告、HTTP 回應、Provider 狀態與事件。不要從教學版本號推算最新版本。 |
| 用什麼方法？ | Gradle Wrapper、JDK 25、dependencyInsight、JUnit、ApplicationContextRunner、兩個並存的 Spring Context、隨機埠 HTTP、可暫停的上游、原子替換檔案、原生執行檔黑箱驗收。 |
| 誰能判定正確？ | 對照規範條號與外部可觀察結果。讓未參與實作的人從乾淨 checkout 重跑，故意破壞一項規則後驗證測試真的會失敗。 |

### 要解決的具體問題

Gate 的 `GatewayConfig.messagesRoute()` 目前依 `OpenAiProperties.isConfigured()` 決定是否註冊 `POST /v1/responses`。若已安裝金鑰，維運人員希望暫停新請求，後續恢復時不改程式、不換金鑰、不重建映像。這個案例只用來設計驗收，實作在新專案的 sample。

| 情境 | 由誰決定 | 改值何時生效 |
| --- | --- | --- |
| 有沒有資料來源、金鑰、路由、GCP 或 Docker Compose | Boot 組態、Bean 條件、部署及安全政策 | 建置或啟動。既有 Bean 不會因旗標更新而重建。 |
| 本機開、測試關、某個測試類別開 | Boot 外部設定、profile、測試屬性 → Properties Provider | 建立該 Context 時。改 YAML 不承諾自動重讀。 |
| 暫停新請求、恢復、分群 | 每次進入功能時由 Client 評估一次 | Provider 採用新規則後的下一次操作。 |
| 已送出首筆 SSE、同一次上游重試 | 沿用入口決定 | 不重新選分支、不切換模型、不重播、不重複計量。 |
| JWT、授權、費用限制、憑證與稽核 | 各自的強制控制 | 旗標只能再縮小可用範圍，永遠不能繞過。 |

新增功能仍要定義一次「在哪裡判斷、兩個分支做什麼、未知時回什麼」。之後改值只動設定。移除已穩定的舊分支仍是一次程式變更。

## 2. 版本與查證方法

### 查核基線

| 項目 | 本次查到的版本與證據 | 下次要查什麼 |
| --- | --- | --- |
| CNCF | [OpenFeature 專案頁](https://www.cncf.io/projects/openfeature/) 列為 Incubating，2022-06-17 加入，2023-11-21 晉級 | 成熟度與規範各章穩定度分開判讀。OpenFeature 定義評估介面，控制台、權限、儲存、分發及更新時限由實作決定。 |
| 核心規範 | [v0.9.0，2026-07-29](https://github.com/open-feature/spec/releases/tag/v0.9.0) · [固定原文](https://github.com/open-feature/spec/tree/v0.9.0/specification) | [Releases](https://github.com/open-feature/spec/releases) 最上面的 `specification/assets/provider-tck/v0.1.0` 是 10 月的測試資產。只比對根標籤 `^v[0-9]+[.][0-9]+[.][0-9]+$`，排除預覽，依語意版本排序。 |
| 線上規範差異 | [v0.9.0 至本次 main 快照](https://github.com/open-feature/spec/compare/v0.9.0...1a20275d60843a4e9aa3f0b0b04bf89c13d075e5) | 六章中的差異為 Hooks 新增 4.3.10，要求後續 Hook 看見前序 before 合併結果。列為前瞻測試，不冒稱已是 v0.9.0 要求。 |
| Java SDK | [dev.openfeature:sdk:1.23.0](https://github.com/open-feature/java-sdk/releases/tag/v1.23.0)，2026-09-28 · [原始碼](https://github.com/open-feature/java-sdk/tree/v1.23.0/src/main/java/dev/openfeature/sdk) · [官方功能矩陣](https://openfeature.dev/docs/reference/sdks/server/java/) | 版本號獨立於規範。核對 Java 方法、實驗標記與錯誤語意，尤其是事件與 isolated API。 |
| Spring | [Boot 4.2.1](https://repo.maven.apache.org/maven2/org/springframework/boot/spring-boot/maven-metadata.xml)、Java 25、Gradle 9.9.4，沿用 Gate 工作環境 | [Boot 同版自動組態原文](https://github.com/spring-projects/spring-boot/blob/v4.2.1/documentation/spring-boot-docs/src/docs/antora/modules/reference/pages/features/developing-auto-configuration.adoc) · [外部設定](https://docs.spring.io/spring-boot/reference/features/external-config.html) · [AOT](https://docs.spring.io/spring-boot/reference/packaging/aot.html)。浮動文件本次顯示 4.2.0，有差異回到 4.2.1 tag。 |
| 社群整合 | [Arconia 1.0.0 核心](https://repo.maven.apache.org/maven2/io/arconia/arconia-openfeature/1.0.0/) · [Properties](https://repo.maven.apache.org/maven2/io/arconia/arconia-openfeature-provider-properties/1.0.0/) · [Starter POM](https://repo.maven.apache.org/maven2/io/arconia/arconia-openfeature-spring-boot-starter/1.0.0/arconia-openfeature-spring-boot-starter-1.0.0.pom) | 第三方專案。讀版本目錄內的 `-sources.jar`，特別是 OpenFeatureAutoConfiguration、FeatureProviderSelector、FlagDefinitions、OpenFeatureHealthIndicator。 |
| 動態來源 | [dev.openfeature.contrib.providers:flagd:0.15.0](https://repo.maven.apache.org/maven2/dev/openfeature/contrib/providers/flagd/0.15.0/) · [旗標格式](https://flagd.dev/reference/flag-definitions/) · [JSON Schema](https://flagd.dev/schema/v0/flags.json) | 這是 Java Provider 的版本。讀 Config、FlagdOptions、InProcessResolver、FileQueueSource；另核對 flagd 服務版和規則 schema。FILE 不需執行 flagd 服務。 |

接手先在 `docs/evidence/versions.md` 記錄日期、tag、commit、來源、依賴圖及未解差異。可用以下指令重新查核。GitHub 若有多頁須跟隨 Link 分頁；Maven 的 release 也要排除候選版。新版本另開相同測試對照，不直接改基線。

```bash
curl -fsSL 'https://api.github.com/repos/open-feature/spec/releases?per_page=100' |
  jq -r '.[] | select(.draft == false and .prerelease == false) | .tag_name | select(test("^v[0-9]+[.][0-9]+[.][0-9]+$"))'
for lib in dev/openfeature/sdk dev/openfeature/contrib/providers/flagd io/arconia/arconia-openfeature org/springframework/boot/spring-boot; do
  curl -fsSL "https://repo.maven.apache.org/maven2/$lib/maven-metadata.xml" | grep '<release>'
done
```

### 規範追蹤表

以 [Conformance](https://github.com/open-feature/spec/blob/v0.9.0/specification/README.md) 判讀規範字眼及條件適用性。章節標章下仍有個別例外。新套件只整合既有 SDK，不宣稱自己實作整份標準。

| 條文與成熟度 | 設計及必驗行為 |
| --- | --- |
| [§1 評估 API](https://github.com/open-feature/spec/blob/v0.9.0/specification/sections/01-flag-evaluation.md)，主章 Stable | §1.1 註冊及替換由 SDK 處理。§1.3、1.4 保留 Boolean、數字、String、結構和 Details。依 1.4.8、1.4.10，異常評估保留呼叫者預設值與錯誤碼，禁止把缺鍵統一當 false。設定或初始化可失敗。無 Provider 的 no-op 與已有 Provider 但缺鍵要分測。 |
| §1.6、1.7 Hardening，§1.8 Experimental | Java 用 `Client.getProviderState()`。1.1.1 對 singleton 是 SHOULD。Spring 使用 `createIsolated()` 作為每個 Context 的邊界，禁止跨 Context 共用同一個 Provider。這是明確採用的實驗 API，升版需再驗。 |
| [§2 Provider](https://github.com/open-feature/spec/blob/v0.9.0/specification/sections/02-providers.md)，介面 Stable，生命週期、狀態含 Hardening | 2.2 回傳值、variant、reason、metadata 或錯誤。2.4、2.5、2.8 與[遷移說明](https://github.com/open-feature/spec/blob/v0.9.0/specification/appendix-e-migrations.md)要求查核初始化、事件與 shutdown。新版生命週期事件由 Provider 負責，舊實作的相容機制由 SDK 處理。Starter 不自行補發 READY，也不自行再次 initialize。 |
| [§3 Context](https://github.com/open-feature/spec/blob/v0.9.0/specification/sections/03-evaluation-context.md)，Hardening，3.3 Experimental | 伺服器採 dynamic context。3.1.1 targeting key 選填，特定策略可能要求。3.2.3 合併順序由低到高為 API → transaction → client → invocation → before hooks。請求值以不可變 invocation context 傳入，禁止改全域使用者。 |
| [§4 Hooks](https://github.com/open-feature/spec/blob/v0.9.0/specification/sections/04-hooks.md)，Hardening | 4.4.2 before 按 API、Client、單次評估、Provider 進入，後續階段依堆疊反向。驗證成功 after、失敗 error 與最後 finally，各層註冊順序要實測。禁止把 Hook 當業務授權或把使用者輸入提高為可信屬性。 |
| [§5 Events](https://github.com/open-feature/spec/blob/v0.9.0/specification/sections/05-events.md)，Hardening | 分辨 READY、ERROR、STALE、CONFIGURATION_CHANGED。5.3.5 先更新狀態再呼叫 handler，關機移除監聽。RECONCILING 與 CONTEXT_CHANGED 視 static-context 條件處理。事件不是每請求的評估結果，不能只靠一個變更事件推定所有節點同步。 |
| [§6 Tracking](https://github.com/open-feature/spec/blob/v0.9.0/specification/sections/06-tracking.md)，Experimental | 追蹤業務轉換與評估的關聯。首版不呼叫 track、不混入 Gate 用量事件、不作計費。 |
| 附錄 | [A 記憶體 Provider](https://github.com/open-feature/spec/blob/v0.9.0/specification/appendix-a-included-utilities.md)與 [B Gherkin](https://github.com/open-feature/spec/blob/v0.9.0/specification/assets/gherkin/evaluation.feature)作案例來源。[C OFREP](https://github.com/open-feature/spec/blob/v0.9.0/specification/appendix-c/index.md)是遠端評估協定，不能與 flagd 原生 gRPC 混用。[D 可觀測性](https://openfeature.dev/specification/appendix-d/)搭配 [OTel 語意慣例](https://opentelemetry.io/docs/specs/semconv/feature-flags/feature-flags-events/)，後者仍標為 Development。 |

## 3. 先決定要不要寫新套件

用相同案例比較「測試覆寫、執行時切換、故障可見、無隱含環境變更、可產生原生映像」。下表區分已讀文件與實際跑過的結果。

| 候選 | 已有能力 | 缺口及採用條件 |
| --- | --- | --- |
| Boot 原生 `@ConfigurationProperties`、`@ConditionalOnProperty`、`@Profile` | 組態、建立 Bean、測試替換 | 只有啟動差異時最簡單。變更需要重新建立 Context，不能靠這些條件關閉已存在的路由。 |
| [OpenFeature 官方 Boot 教學](https://openfeature.dev/docs/tutorials/getting-started/java/spring-boot/) | SDK 與 flagd 的手寫 Bean 範例 | 當作對照組，不照抄單例、依賴版本或每個專案各寫一份初始化。 |
| [Arconia](https://docs.arconia.io/arconia/latest/openfeature/) + [Properties](https://docs.arconia.io/arconia/latest/openfeature/properties-provider/) | API、Client、Hook、context contributor、`@FeatureGate`、[測試](https://docs.arconia.io/arconia/latest/openfeature/guides/testing/)、健康及指標 | 環境與測試需求優先直接採用。完整 starter 額外引入 `arconia-core-bootstrap-profiles`。若不想引進 profile 策略，用核心模組搭配 Boot starter。兩種組合均有下節實驗。 |
| [iromu Spring Boot OpenFeature](https://spring-openfeature.iromu.org/) | 文件列出 Boot 4、Provider starters、健康、Security 及 `@ToggleOnFlag` | 僅文件比較。先查最新已發布模組是否直接滿足 FILE、Context 隔離及 Native 要求。不可同時載入兩組功能相同的自動組態。 |
| **建議的新套件** | 用 Arconia 核心管理生命週期，提供 flagd FILE 自動組態、發佈前驗證範例、故障與 Native 測試 | 相較手寫 `@Bean` 的實際價值須由第 9 節證明。若既有模組已全部滿足，交付可執行範例和契約測試，優先回饋上游，停止複製同功能套件。 |
| 自建 SDK、規則引擎、管理後台 | 可自訂所有行為 | 會自行承擔型別、事件、分群、協定、稽核和升版成本。首版排除。 |

對於 **Gate 現有私有方法**，不要僅加方法註解。`this::handleResponses` 和同物件呼叫不保證經過 Spring proxy。優先在入口直接呼叫 `Client`。若應用有可代理的公開服務方法，可另測 Arconia 的 `@FeatureGate`，並確認其拒絕例外能正確轉成該 API 的錯誤格式。

## 4. 本次原型與重現方式

本次在 Gate 目錄外建立一次性 Gradle 探針，使用 Gate Wrapper、JDK 25.0.1、Spring Boot 4.2.1 BOM、非 Web 的 `SpringApplication.run`。沒有改 Gate 的依賴或啟動服務。以下是單機觀察，不能當作延遲或可用性保證。

### 4.1 可重現基線

在新專案的 sample 使用以下 Gradle 依賴。先用完整 `io.arconia:arconia-openfeature-spring-boot-starter:1.0.0` 取代前兩個 implementation，再切回下列組合對照。實驗同時放兩種 Provider 的類別，Properties 與檔案案例各自啟動，不同時啟用兩個 Provider。

```groovy
dependencies {
    implementation platform('org.springframework.boot:spring-boot-dependencies:4.2.1')
    implementation 'org.springframework.boot:spring-boot-starter'
    implementation 'io.arconia:arconia-openfeature:1.0.0'
    implementation 'io.arconia:arconia-openfeature-provider-properties:1.0.0'
    implementation 'dev.openfeature.contrib.providers:flagd:0.15.0'
}
```

- 建立兩個獨立 `@SpringBootConfiguration @EnableAutoConfiguration` Context，分別傳 `--arconia.openfeature.flags.openai-responses.enabled=true` 與 `false`。直接注入 `dev.openfeature.sdk.Client`，以相反的預設值評估。兩邊 `OpenFeatureAPI` 物件不同，結果分別為 `true/STATIC`、`false/DISABLED`。關閉 true 那邊，另一邊仍回 false。缺少的鍵用 true 當預設得到 `true/ERROR/FLAG_NOT_FOUND`。
- 純 SDK 對照：以 `InMemoryProvider` 建立值 true 的 sample，執行 `updateFlags(Map.of())` 後仍為 true，`updateFlag` 指定 false 才轉為 false。1.23.0 的 updateFlags 是 putAll，不會刪除舊鍵，也不保證多鍵快照原子性。測試不能以空 Map 清理共享狀態。
- Gradle `runtimeClasspath` 與 `dependencyInsight` 確認 SDK 1.23.0。加入 FILE 後，flagd-core 範圍解析到 3.0.0，grpc-netty-shaded 1.82.0 → 1.84.1，OTel API 1.63.0 → 1.68.0，另見 Jackson 2 databind 2.22.3。即使只讀檔仍有 gRPC 依賴。保留為選裝模組，先做 linkage 與 Native 驗證再考慮排除，不能僅看版本號就認定衝突。

### 4.2 真正不重啟的對照實驗

在全新的 sample Context 不設任何 `arconia.openfeature.flags`，設定 `--arconia.openfeature.startup=fail-fast`。先用下列手寫 Bean 作為基準，再換成新 starter，兩者必須跑同一套案例。這段是基準程式，正式套件由 Boot 從組態繫結絕對路徑。

```java
import dev.openfeature.contrib.providers.flagd.Config;
import dev.openfeature.contrib.providers.flagd.FlagdOptions;
import dev.openfeature.contrib.providers.flagd.FlagdProvider;
import org.springframework.context.annotation.Bean;

@Bean(destroyMethod = "")
FlagdProvider fileProvider() {
    return new FlagdProvider(FlagdOptions.builder()
        .resolverType(Config.Resolver.FILE)
        .offlineFlagSourcePath(java.nio.file.Path.of("flags.json").toAbsolutePath().toString())
        .offlinePollIntervalMs(100)
        .build());
}
```

在啟動前寫入 `flags.json`。SDK 的 key 是 `sample`。此為 flagd 格式，OpenFeature 不規定儲存格式。

```json
{
  "flags": {
    "sample": {
      "state": "ENABLED",
      "variants": { "on": true, "off": false },
      "defaultVariant": "on"
    }
  }
}
```

沿用同一個 Client，每步呼叫 `getBooleanDetails("sample", false)` 及 `getProviderState()`。同目錄暫存檔寫完後用 `Files.move` 配合 `ATOMIC_MOVE`、`REPLACE_EXISTING`，除指定步驟外確保 mtime 毫秒數遞增。探針每次替換後在 1.2 秒取樣。正式測試要用有截止時間的條件等待。

| 依序操作 | 值 | reason / error | 狀態 |
| --- | --- | --- | --- |
| 初始 on | true | STATIC | READY |
| defaultVariant 改 off | false | STATIC | READY |
| 改回 on | true | STATIC | READY |
| 寫入只有一個左大括號的壞 JSON | true | STATIC | STALE |
| 改為合法空集合 `{"flags":{}}` | false | ERROR / FLAG_NOT_FOUND | READY |
| 還原 on | true | STATIC | READY |
| 將 off 暫存檔時間設成上一份相同的毫秒再替換 | true | STATIC | READY |
| 在隔離目錄移除來源檔 | true | STATIC | STALE |
| 重建 off，3 秒後讀取 | true | STATIC | STALE |

完整 starter 和直接引入核心兩種組合，以上結果一致。0.15.0 的 `FileQueueSource.init()` 以 `currentTS > lastTS` 判定更新，讀取錯誤可使該監看執行緒退出。3 秒觀察不能證明永遠無法恢復。Arconia 1.0.0 的 `OpenFeatureHealthIndicator` 將 READY、STALE 都映為 UP，依據為來源碼，未實測 Actuator HTTP。

**設計後果**：`false` fallback 只在無法正常評估時生效。快取舊 true 仍可能是成功評估。要可確認關閉，發布者必須讀回特定版本的行為；有強制停用要求時加入獨立的流量或授權控制。禁止用單一健康綠燈證明旗標更新成功。

## 5. 消費端應該看到什麼

### 情境 A：只依環境或測試改值

安裝 Arconia 核心和 Properties 模組。範例專案的 `application.yaml` 放以下設定。使用單一小寫 kebab-case key，透過明確佔位符映射環境變數，避免環境變數名稱轉換造成 Map 鍵變形。含點號的鍵另測 Boot 中括號繫結。

```yaml
arconia:
  openfeature:
    flags:
      openai-responses:
        enabled: ${OPENAI_RESPONSES_ENABLED:false}
```

本機可在 `application-local.yaml` 覆寫同一屬性。測試使用 `@SpringBootTest(properties = "arconia.openfeature.flags.openai-responses.enabled=true")` 和另一個明確 false 的測試類別，兩者不要改 static 單例。若同一測試內需切換，改用該測試獨有的 InMemoryProvider，別同時註冊 Properties Provider。使用 [Spring 測試屬性優先序](https://docs.spring.io/spring-framework/reference/testing/testcontext-framework/ctx-management/dynamic-property-sources.html)驗證覆寫，不自己重寫一套 precedence。

以下是只覆寫這個測試類別的範例。若要驗證業務層，再從 HTTP 入口確認關閉時沒有呼叫上游。避免在平行測試中寫入共享的系統屬性。

```java
@SpringBootTest(properties = "arconia.openfeature.flags.openai-responses.enabled=false")
class ResponsesOffTests {
    @Autowired dev.openfeature.sdk.Client flags;

    @Test
    void explicitlyDisabled() {
        var result = flags.getBooleanDetails("openai-responses", true);
        assertThat(result.getValue()).isFalse();
        assertThat(result.getReason()).isEqualTo("DISABLED");
        assertThat(result.getErrorCode()).isNull();
    }
}
```

這裡故意傳 true 作為預設值。如果測試誤拼 key，應回傳 true 並帶錯誤，避免把「功能確實被關閉」與「設定根本不存在」都測成綠燈。此測試對應 Arconia 的布林 Properties Provider，不能直接當成其他 Provider 的共同契約。

### 情境 B：執行中切換

只安裝下節的 FILE starter，不同時宣告上述 flags。下列 `samzhu.openfeature` 為**待實作**屬性，不屬於 OpenFeature 或 Arconia。實際旗標檔沿用 §4.2，將 sample 改名為 openai-responses。

```yaml
samzhu:
  openfeature:
    file:
      path: /etc/my-app/flags.json
      poll-interval: 5s
arconia:
  openfeature:
    startup: fail-fast
```

兩種模式的業務入口使用同一個注入的 `Client`。首版 sample 的非敏感實驗分支允許沿用最後有效設定。若業務要求 stale 時關閉，需另定新鮮度政策，禁止宣稱只讀一次 READY 就有強一致性。

```java
boolean allowResponses(dev.openfeature.sdk.Client flags) {
    return flags.getBooleanValue("openai-responses", false);
}
```

示範入口先做原本的安全與可用性檢查，再呼叫一次上述方法。關閉時 sample 回 HTTP 503、穩定錯誤碼 `feature_disabled`，零上游、零用量事件。啟用時原樣走既有處理器。這是 sample 的決定，Gate 未來若導入須另外確認錯誤契約。不要在每筆 SSE 或 retry 重新求值。

### 情境 C：同一環境的不同測試者

先在 sample 用已驗證的合成 tenant A、B 和缺值做對照。以 `ImmutableContext` 傳入不透明 targeting key 和允許的屬性，使用 `Client.getBooleanDetails(key, false, context)`。信任來源由應用提供，starter 不自行讀取 header、JWT、email、IP 或任意 metadata。分群規則置於 Provider。需求為百分比分流時另驗相同 key 的穩定性與不同 Provider 的演算法差異；首版不自行實作雜湊或跨 Provider 一致性。

## 6. 新專案的介面與模組

名稱與座標暫定 `io.github.samzhu:openfeature-flagd-file-spring-boot-starter`，不使用 `org.springframework`、`dev.openfeature` 或官方專案名義發布。首版目標為一般 JVM 上的 Boot 原生用法，GraalVM Native Image 另列驗收。建議目錄如下。

```text
openfeature-spring-boot/
  gradle/                       Wrapper、版本目錄、鎖定檔與驗證資料
  openfeature-flagd-file-spring-boot-starter/
    src/main/java/.../file/     FileProviderAutoConfiguration、FileProviderProperties、package-info.java
    src/main/resources/META-INF/spring/
      org.springframework.boot.autoconfigure.AutoConfiguration.imports
    src/test/                    條件、繫結、隔離、生命週期、檔案故障
  samples/
    properties/                  無 flagd 的環境與測試對照
    file/                        HTTP、SSE、FILE、AOT 及 Native 驗收
  scripts/                       驗收、原子替換與報告摘要
  docs/                          決策、規範追蹤、證據與維運方式
```

### 組裝契約

1. 單一小型 `java-library` 同時放 starter 和自動組態，普通 jar，不打 bootJar。Boot 外掛只套 sample。以 API 依賴公開 SDK Client，納入 Boot starter 與 `arconia-openfeature` 核心，內部依賴 flagd。別把 FILE 的 gRPC、測試工具、Actuator、Security、Web、Cloud 或資料庫帶進 Properties sample。若要多種 Provider，等第二個確定需求再拆模組。
2. 在 imports 只列本套件的 `@AutoConfiguration`。以 `beforeName` 對準 `io.arconia.openfeature.autoconfigure.OpenFeatureAutoConfiguration`，在其選取 Provider 之前提供 Bean 定義。用 `@EnableConfigurationProperties` 和 Boot configuration processor 產生 IDE metadata，不做全域 component scan。若同時安裝 Properties 模組，額外驗證其 `PropertiesFeatureProviderAutoConfiguration` 的順序。**不能靠發現順序選勝者**。
3. `@ConfigurationProperties("samzhu.openfeature.file")` 使用 `Path path`、`Duration pollInterval`。安裝 FILE starter 即表示選擇 FILE，無第二個 `enabled` 布林；沒有檔案路徑時清楚失敗。預設 5 秒沿用 Provider 0.15.0。轉成毫秒時要求正整數、無截斷且可放入 int，驗證絕對路徑、可讀一般檔案，拒絕網路 URI、目錄、FIFO、不可讀及空白值。對容器掛載與 symlink 明訂允許根目錄及真實路徑檢查，不能只做字串前綴比對。
4. 唯一新 Bean 是 `FlagdProvider`，用 §4.2 builder，明訂 `Config.Resolver.FILE`、path 與 interval。不要讓 `FLAGD_RESOLVER` 靜默切回 RPC。依實際原始碼列出仍會讀的 `FLAGD_*` 變數和部署限制。無需為每個 option 加一個鏡像屬性。
5. 自動組態使用 `@ConditionalOnClass` 隔離可選型別；公開依賴缺失由建置或 sample 的必要注入明確失敗。使用者已有 `OpenFeatureAPI`、`Client` 或自訂 `FeatureProvider` 時，本模組退讓，不讀檔也不關閉他人 Bean。退讓條件必須涵蓋 properties 註冊與驗證。應用只自訂 Client 時仍可能觸發 Arconia 自身的 API 自動組態，驗收實際 Bean 圖，不承諾第三方行為隨本套件退讓。
6. 同時設定 FILE 和 `arconia.openfeature.flags` 視為誤配置，啟動失敗並指出兩個屬性名。先用 Binder 檢查 Map，避免被另一個 Provider 的 missing-bean 條件靜默吞掉。對真正自訂的 Provider 優先退讓。多個手寫 Provider 由 Arconia 原有 selector 處理，首版只支援單一來源；拒絕自行串接 fallback 或偷偷把測試 Provider 加到正式環境。
7. Arconia 建立 isolated API 和 Client，API 負責初始化與 shutdown，FILE Bean 指定 `destroyMethod = ""`。別再建立第二個 singleton 或在 `@PostConstruct` 註冊兩次。保留 `arconia.openfeature.startup` 的 `await`、`background`、`fail-fast`。預設 await 不等於失敗就終止。sample 明確用 fail-fast，另驗檔案格式錯誤時 Provider 是否真的拋錯。若 Provider 回 stale 而未拋錯，要求必要旗標的 sample 另做啟動探測與部署前檢查。不要承諾無上限的 wait 能在指定秒數內返回。
8. 保持 API 邊界小。直接用 SDK Client、Details 與 Arconia 已有的 customizer。不新增自訂 SDK facade、annotation、ThreadLocal、自製規則解析器、通用快取、HTTP 寫入端點或排程掃描器。複雜決策由每個應用自己的門面一次算好。跨執行緒傳決策值或明確 context，不共享可變使用者資料。

### 運維、資安與撤回

- 開關定義要有 key、用途、owner、建立日、清除日、環境、預設分支、故障政策與復原步驟。範例在版本管理中附一份 catalog。臨時 rollout 完成後先讓程式永遠走保留的分支，再刪除旗標。不能先刪鍵導致舊程式突然退回 false。
- 每次規則變更先驗證固定版 JSON Schema、業務必要鍵與變體型別，再在獨立程序用同版 Provider 試讀。限制寫入者、檔案大小、路徑與變更權限。設定內容不可包含密鑰、任意執行碼或個資。保留操作者、變更單、時間、上一版與新版摘要。JVM 只有讀取權限。
- 發布採同檔案系統內暫存、驗證、確保 mtime 大於目標檔、原子替換、逐實例讀回。若不支援原子替換，停止發布。回滾也必須用新的修改時間重新寫入上一版。絕不先刪正式檔。目標平台若使用符號連結、Kubernetes ConfigMap、唯讀映像或 Cloud Run，先證明檔案真的能被替換並被觀察到；否則採啟動覆寫或另外評估遠端 Provider。
- 監控分開看「應用活著」「Provider 狀態」「預期 revision 已生效」。可在同一份規則加固定字串 `config-revision`，從內部驗收工具讀出，比對部署目標與一個實際功能鍵。它只能證明取樣時的讀值，不保證多次評估同一快照。不能用檔案年齡推定故障。各實例回報不一時暫停 rollout、撤回或逐一重啟。
- 先驗 Arconia 已有的 HealthIndicator 與 Micrometer。若健康為 UP 但 STALE 無法告警，才補低基數狀態指標或事件監聽。錯誤日誌限流，僅記 provider、受控 key、reason、錯誤碼與狀態轉換。不記原始值、規則全文、使用者、token、對話、完整 context。測試壞 JSON 也要掃描第三方日誌。禁止預設暴露旗標清單或管理介面。
- 若檔案遺失後重建仍無更新，先恢復已驗證的檔案，再重啟受影響的實例並查 revision。若業務要求自動恢復而官方 Provider 無法達標，回報可重現案例並改評估受支持的遠端 Provider。不要在 Spring 中疊加第二個監看器。

## 7. Spring AOT 與 Native Image

「Spring 原生整合」指依 Boot 慣例安裝與覆寫。「GraalVM 原生映像相容」必須由可執行檔證明。兩個 sample 分別建置，程式啟動後只切旗標值，不依遠端評估結果決定是否建立 Bean。

- 固定 Bean 圖，特別注意 Arconia Properties 的 `OnFeatureFlagsConfiguredCondition` 會從 Environment 綁定非空 flags Map。AOT 建置時無鍵、執行時才新增第一個鍵，可能根本沒有該 Provider。驗有鍵改值、建置無鍵及不同 profile 三種情形，將結果寫入相容性表。
- FILE 自動組態不能在掃描類別或註冊 Bean 定義時讀檔、連網或啟動監看器。讓 `processAot` 在沒有正式檔與金鑰時執行。以同一個 binary 在兩個不同路徑啟動，證明路徑未烙入建置產物。避免以建置期的 property condition 切換實例模式。
- 以實際原生執行檔啟動測試覆蓋 SDK、flagd、序列化器、ServiceLoader、反射及檔案輪詢。只為可重現的缺口補最小 RuntimeHints。不要全面開放所有類別反射。ApplicationContextRunner 僅用於 JVM；`processAot`、`nativeCompile` 或能啟動均不能取代改值後的 HTTP 驗收。
- 發布矩陣分列 Boot、JDK、GraalVM、OS、CPU、JVM、AOT JVM、native 的結果。首版只承諾已跑過的組合。Native 未通過時限標 JVM 可用，若目標為 Gate 原生映像則不得標記可導入。

## 8. 執行順序與交付門檻

先驗證現成元件，再決定產品範圍。M0 和 M1 決定哪些程式值得長期維護。每批各有可獨立重跑的結束條件。M0 完成後可以分開做 Properties sample 和 FILE 基準；兩者跑通才開始 M2。M3 的故障結果須先確定，再核對 M4 原生映像是否一致。

| 批次 | 輸出 | 通過條件 |
| --- | --- | --- |
| M0 核對供給 | `docs/evidence/versions.md`、依賴圖、替代方案決策 | 重查 §2 各來源與最新版，實跑 §4。證明現成模組缺什麼。能直接滿足時記錄採用方式，不另包同名 starter。 |
| M1 建最小使用案例 | Wrapper、版本目錄、properties sample、HTTP 測試、手寫 FILE 基準 | 相同應用二種環境相反，測試無污染。真實檔案切換在同 PID 生效。與舊值、壞檔、刪鍵對照。 |
| M2 以套件取代手寫 Bean | FILE starter、imports、metadata、繁中 Javadoc 與設定範例 | 移除 sample 手寫 Bean，M1 同一套斷言全綠。以 jar 從獨立消費端載入，沒有掃描套件或手動 import。 |
| M3 驗故障和安全 | 變更腳本、診斷手冊、並行及故障測試 | §9 的 JVM 案例通過，能辨識 STALE 與版本落後，已證明關機釋放、回滾和隱私。 |
| M4 驗交付物 | AOT / native 記錄、JAR / POM / Gradle metadata、示範與 CI | 依 §7 跑真實執行檔。以隔離本機 Maven repo 驗發布內容。核對授權、SBOM、依賴鎖及版本相容性。 |
| M5 獨立複核 | `docs/evidence/acceptance.md`、已知限制、導入及移除指南 | 新環境重跑，故意移除 request snapshot 或修改 fallback 讓相應測試失敗，再恢復。只回報結果，不代為對外發布。 |

### 新專案建好後的命令契約

以下是新儲存庫應提供的命令，**不可在 Gate 假設已有這些子專案或腳本**。M0 先確認 JDK 和 Wrapper，M4 才需要 GraalVM 25 及 native build tools。CI 不得使用真實上游或付費密鑰。

```bash
./gradlew --version
./gradlew :samples:file:dependencies --configuration runtimeClasspath
./gradlew :samples:file:dependencyInsight --dependency dev.openfeature:sdk --configuration runtimeClasspath
./gradlew :samples:file:dependencyInsight --dependency grpc-netty-shaded --configuration runtimeClasspath
./gradlew :samples:file:dependencyInsight --dependency opentelemetry-api --configuration runtimeClasspath
./gradlew :samples:properties:dependencies --configuration testRuntimeClasspath
./gradlew :openfeature-flagd-file-spring-boot-starter:test
./gradlew clean check
./gradlew :samples:file:bootJar :samples:properties:bootJar
./gradlew :samples:file:processAot :samples:properties:processAot
./scripts/acceptance.sh jvm
./scripts/acceptance.sh aot
./gradlew :samples:file:nativeCompile :samples:properties:nativeCompile
./scripts/acceptance.sh native
```

`acceptance.sh` 應只建立自己的暫存目錄、隨機埠和程序。記下 PID、binary 雜湊、版本、開始時間、每步狀態及結束碼。以有截止時間的輪詢等待實際結果，超時列出最後狀態。結束時回收自己啟動的程序和檔案。失敗不得把旗標檔、環境或密鑰整份寫入 CI。套件發布驗收另由 Gradle 測試 fixture 載入本地發布座標，避免 source project dependency 遮住缺失的 POM 或資源。

## 9. 驗收清單與證據

每列要有測試名稱、輸入和預期。測試模式的 100 ms 輪詢與 5 秒上限是讓 CI 在失敗時終止的起始設定，不能當成正式環境 SLA。先跑一次冷啟動和重複更新，若 CI 抖動先查監看器、時間精度和初始化，不靠無限延長等待掩蓋失敗。

| ID | 操作 | 可觀察通過條件 |
| --- | --- | --- |
| A01 | 只引入 Properties 範例，依序用預設、local、環境變數、測試屬性啟動 | 相同請求按實際 Boot 優先序切換，原本的 profile 不被偷偷加入或覆蓋，無旗標網路連線。 |
| A02 | 以 ApplicationContextRunner 測 FILE starter、使用者 API、Client、Provider、衝突設定、依賴缺失 | 正常只建一個 FILE Provider，API / Client 唯一可注入；退讓不讀檔。雙來源有可理解的錯誤，缺類別不因未選用模組載入而崩潰。 |
| A03 | 缺 path、空白、不可讀、相對路徑、URI、目錄、非法間隔、溢位 | FILE 模式在安全邊界拒絕，訊息含屬性名和補救方式，沒有意外連線 localhost:8013。 |
| A04 | 無 Provider、缺鍵、型別錯誤、明確 false、停用、結構及整數邊界 | 核對 value、reason、errorCode，必要時 variant。缺鍵與關閉不同。停用行為依個別 Provider 測，不能把 Arconia 布林的 false 推廣到全部實作。 |
| A05 | 兩 Context 同 key 相反值，平行讀取後關閉其中一個再重建 | 值、Hooks、事件均隔離，另一個仍可用。重複關閉不重複 shutdown，無殘留檔案監看執行緒。 |
| A06 | 同時送 tenant A、B、無 targeting key、偽造 header；測相同欄位五層優先序 | 回覆符合受信來源與 §3.2.3，無跨使用者污染。跨執行緒仍使用原決策。 |
| A07 | Hook 成功、before 失敗、after 失敗，Provider 初始化成功與失敗 | 記錄順序、error、finally、狀態轉換與移除監聽後結果；不重複發出生命週期事件。未符合條文時記 SDK 版本差異，不改寫 SDK 行為假裝通過。 |
| A08 | 同 PID 先 off，再 on，再 off。每次只改外部 JSON，固定送相同 HTTP 請求 | 依序 503、200、503。上游及測試用量通道各只收到中間一筆，沒有重啟或重新綁定路由，請求執行緒不直接讀檔。 |
| A09 | on 時送 SSE，上游送第一筆後暫停。確認呼叫端收到才改 off，再送新請求，最後放行舊串流 | 舊串流一次完成、次序正確，新請求遭拒。上游只收一個原始請求，只有一筆成功用量。 |
| A10 | 模擬可重試錯誤，重試期間切換。另測持續 429 | 同次操作沿用原決策，中間錯誤只記安全日誌，成功只計一次，最終 429 零用量事件。此為 Gate 情境的 sample 驗收，不讓 starter 實作 HTTP 重試。 |
| A11 | 合法空 flags、壞 JSON、缺檔、恢復、相同或較舊 mtime、合法回滾 | 看值、狀態、revision 三者。合法刪鍵回 fallback；舊 revision 不得報更新成功。若監看退出，照復原手冊實跑並記錄需不需要重啟。 |
| A12 | 有無 Actuator、Micrometer，新增未知旗標名稱、敏感字串與大量不同使用者 | 無可選依賴也能啟動。無高基數標籤、機密或完整 context。STALE 可辨識，不把旗標服務中斷直接接到 liveness。 |
| A13 | 更換 JVM、AOT JVM、Native，各用同一產物重跑 A01、A08、A09、A11 | 按產物適用模式記錄通過或限制。不可用 JVM 結果替代 Native 結果，未安裝 GraalVM 只能記未驗。 |
| A14 | 從獨立範例只用發布座標啟動，檢視 jar、metadata、來源、授權及依賴 | imports 與 IDE metadata 均在 jar，無應用程式入口、測試資料、私密設定及非必要 provider，JVM 實際發出請求成功。 |

最低交接證據包含 `git rev-parse HEAD`、工作樹差異、Java / Wrapper 版本、實際依賴、命令與結束碼、JUnit XML 的執行 / 略過 / 失敗 / 錯誤數、A08 至 A11 的 PID 與時間序列、撤回結果、Native 平台和二進位識別。每一項標為通過、失敗、未驗或不適用，後兩者附原因。遇到既有失敗要以乾淨基點和同一入口對照。

## 10. 仍需產品或部署方決定的事項

| 決定 | 可先採用的驗證假設 | 何時必須確認 |
| --- | --- | --- |
| 名稱、group、授權、開源與否 | 使用上面的暫名，只做本機建置 | 建立正式遠端、承諾相容或公開發布前 |
| 正式環境是否有可可靠更新的檔案 | 先跑本機 FILE，另留純設定模式 | 正式採用前用真實掛載與多實例實測。沒有可靠分發就選遠端 Provider，另定 TLS、權限、時限和斷線策略。 |
| 哪些功能允許沿用舊值 | 只拿非安全性功能示範；沒有資料時用 false | 每個功能導入前，由 owner 定義可接受的舊值時間、停用回應和緊急處置。 |
| 是否接受 Arconia 和 isolated API 的升級風險 | 鎖定已驗證版本，呼叫端只依賴 OpenFeature Client | 若不接受，在 M0 另外估算直接管理 SDK 的生命週期與測試成本。 |
| Java、Boot、Native 支援範圍 | 先以 Gate 的 JDK 25、Boot 4.2.1 為樣本 | 需要其他版本或平台時，新增 CI 實測後再列入支援。 |

**本輪完成邊界**：已核對規範、JAR 原始碼及解析版本，實跑 §4 的 JVM 探針。尚未開發可發布套件，未驗 Gate 導入、正式分發、並行壓力、原生映像或其他平台。§8、§9 是後續工作，不能當作已通過的報告。
