package io.github.samzhu.gate;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.time.Instant;
import java.util.Date;
import java.util.List;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;

import com.nimbusds.jose.JWSObject;
import com.nimbusds.jwt.JWTClaimsSet;
import com.sun.net.httpserver.Headers;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpHandler;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.parallel.Execution;
import org.junit.jupiter.api.parallel.ExecutionMode;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.cloud.stream.binder.test.EnableTestBinder;
import org.springframework.cloud.stream.binder.test.OutputDestination;
import org.springframework.cloud.stream.function.StreamBridge;
import org.springframework.messaging.Message;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import io.github.samzhu.gate.service.ApiKeyRotationService;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.verify;

/**
 * 從 HTTP 入口驗收 JWT 驗證、上游轉送及用量事件。每次執行重新產生簽章金鑰，
 * 只有公開金鑰會送到本機 JWKS 端點。所有案例共用同一個 Gate 和測試通道。
 */
@EnableTestBinder
@ActiveProfiles("local")
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
    "anthropic.api.keys[0].alias=alpha", "anthropic.api.keys[0].value=test-alpha",
    "anthropic.api.keys[1].alias=beta", "anthropic.api.keys[1].value=test-beta",
    "openai.api.api-key=test-openai-secret", "openai.api.key-alias=openai-test",
    "spring.cloud.stream.bindings.usageEvent-out-0.binder=test",
    "management.otlp.metrics.export.enabled=false"
})
@Execution(ExecutionMode.SAME_THREAD)
@Timeout(20)
class GatewayIntegrationTests {

    private static final String MESSAGES = "/v1/messages";
    private static final String COUNT = MESSAGES + "/count_tokens";
    private static final String TOPIC = "llm-gateway-usage";
    private static final String STREAM = "{\"stream\":true,\"model\":\"測試\"}";
    private static final String ERROR = "{\"type\":\"error\",\"error\":{\"type\":\"rate_limit_error\"}}";
    private static final String JSON = """
        {"id":"msg_test","model":"測試","stop_reason":"end_turn","extra":[1,null],
         "usage":{"input_tokens":7,"output_tokens":3,"cache_creation_input_tokens":4,"cache_read_input_tokens":2,
          "future_usage":{"future_count":19,"free_text":"SYNTHETIC_PRIVATE_USAGE_TEXT"},"api_key":"test-alpha","service_tier":"standard"}}
        """;
    private static final String START = """
        {"type":"message_start","message":{"id":"msg_test","model":"測試","usage":{"input_tokens":7,"cache_creation_input_tokens":4,"cache_read_input_tokens":2,"future_count":19,"prompt":"SYNTHETIC_PRIVATE_USAGE_TEXT","api_key":"test-alpha","service_tier":"standard"}}}""";
    private static final String DELTA = """
        {"type":"message_delta","delta":{"stop_reason":"end_turn"},"usage":{"output_tokens":3}}""";

    private static HttpServer upstream;
    private static HttpClient client;
    private static TestJwtIssuer issuer;
    private static ExecutorService upstreamExecutor;
    private static String token;
    private static String badSignature;
    private static String expired;

    @LocalServerPort int port;
    @Autowired OutputDestination output;
    @Autowired ObjectMapper mapper;
    @MockitoSpyBean ApiKeyRotationService keys;
    @MockitoSpyBean StreamBridge bridge;

    private record Request(String method, URI uri, Headers headers, byte[] body) {}
    private final ConcurrentLinkedQueue<Request> requests = new ConcurrentLinkedQueue<>();
    private volatile HttpHandler responder = exchange -> exchange.sendResponseHeaders(500, -1);

    @BeforeAll
    static void startUpstream() throws Exception {
        client = HttpClient.newHttpClient();
        issuer = new TestJwtIssuer(client);
        token = issuer.local(issuer.claims().subject("test-user"));
        expired = issuer.local(issuer.claims().subject("test-user").expirationTime(Date.from(Instant.EPOCH)));
        badSignature = issuer.invalidSignature();
        String jwks = issuer.publicKeys();
        upstream = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        upstream.createContext("/jwks", exchange -> {
            try (exchange) {
                respond(exchange, 200, "application/json", jwks);
            }
        });
        // 上游暫停 SSE 期間仍須能處理另一位使用者的請求。
        upstreamExecutor = Executors.newVirtualThreadPerTaskExecutor();
        upstream.setExecutor(upstreamExecutor);
        upstream.start();
    }

    @DynamicPropertySource
    static void configureUpstream(DynamicPropertyRegistry registry) {
        // 測試 AOT 會先檢查 JWKS 設定，此時 JUnit 尚未啟動本機伺服器。
        if (upstream == null) return;
        registry.add("GATE_OAUTH_CLIENT_ID", () -> TestJwtIssuer.CLIENT_ID);
        registry.add("anthropic.api.base-url", GatewayIntegrationTests::baseUrl);
        registry.add("openai.api.base-url", GatewayIntegrationTests::baseUrl);
        registry.add("spring.security.oauth2.resourceserver.jwt.jwk-set-uri", () -> baseUrl() + "/jwks");
    }

    private static String baseUrl() {
        return "http://127.0.0.1:" + upstream.getAddress().getPort();
    }

    @AfterAll
    static void stopUpstream() {
        if (upstream != null) upstream.stop(0);
        if (upstreamExecutor != null) upstreamExecutor.close();
        if (client != null) client.close();
    }

    @BeforeEach
    void captureRequests() {
        upstream.createContext("/", exchange -> {
            try (exchange) {
                requests.add(new Request(exchange.getRequestMethod(), exchange.getRequestURI(),
                    exchange.getRequestHeaders(), exchange.getRequestBody().readAllBytes()));
                exchange.getResponseHeaders().set("request-id", "req-test");
                exchange.getResponseHeaders().set("x-request-id", "req-test");
                responder.handle(exchange);
            }
        });
    }

    @AfterEach
    void removeRoute() {
        upstream.removeContext("/");
        output.clear(TOPIC);
    }

    private static void respond(HttpExchange exchange, int status, String type, String body) throws IOException {
        exchange.getResponseHeaders().set("Content-Type", type);
        byte[] bytes = body.getBytes(UTF_8);
        exchange.sendResponseHeaders(status, bytes.length);
        exchange.getResponseBody().write(bytes);
    }

    private HttpRequest.Builder post(String path, String body) {
        return HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
            .timeout(Duration.ofSeconds(10))
            .header("Content-Type", "application/json")
            .header("Anthropic-Beta", "feature-a,feature-b")
            .header("Anthropic-Custom", "extension")
            .header("X-Api-Key", "client-key")
            .header("Cookie", "test=private")
            .header("X-Private", "private")
            .POST(HttpRequest.BodyPublishers.ofString(body));
    }

    private HttpRequest.Builder authenticated(String path, String body) {
        return post(path, body).header("Authorization", "Bearer " + token);
    }

    private HttpResponse<String> send(HttpRequest.Builder request) throws Exception {
        return client.send(request.build(), HttpResponse.BodyHandlers.ofString(UTF_8));
    }

    private void assertJson(HttpResponse<String> response, int status, String body) {
        assertThat(response.statusCode()).isEqualTo(status);
        assertThat(response.headers().firstValue("Content-Type").orElseThrow()).startsWith("application/json");
        assertThat(response.body()).isEqualTo(body);
    }

    private String assertForwarded(String path, String body, String version) {
        assertThat(requests.size()).isEqualTo(1);
        return checkRequest(path, body, version);
    }

    private String assertRetriedOnce(String path, String body) {
        assertThat(requests.size()).isEqualTo(2);
        String first = checkRequest(path, body, "2023-06-01");
        assertThat(checkRequest(path, body, "2023-06-01")).isEqualTo(first);
        return first;
    }

    private String checkRequest(String path, String body, String version) {
        var request = requests.remove();
        assertThat(request.method()).isEqualTo("POST");
        assertThat(request.uri().toString()).isEqualTo(path);
        assertThat(request.body()).isEqualTo(body.getBytes(UTF_8));
        var headers = request.headers();
        assertThat(headers.getFirst("Content-Type")).startsWith("application/json");
        assertThat(headers.get("anthropic-version")).containsExactly(version);
        assertThat(headers.getFirst("anthropic-beta")).isEqualTo("feature-a,feature-b");
        assertThat(headers.getFirst("anthropic-custom")).isEqualTo("extension");
        assertThat(headers.getFirst("Authorization")).isNull();
        assertThat(headers.getFirst("Cookie")).isNull();
        assertThat(headers.getFirst("X-Private")).isNull();
        assertThat(headers.getFirst("X-User-Id")).isNull();
        assertThat(headers.get("x-api-key")).hasSize(1);
        String key = headers.getFirst("x-api-key");
        assertThat(key).isIn("test-alpha", "test-beta");
        return key.substring("test-".length());
    }

    @ParameterizedTest
    @ValueSource(strings = {MESSAGES, COUNT})
    void rejectsMissingExpiredAndInvalidCredentialsBeforeProxying(String path) throws Exception {
        String future = issuer.local(issuer.claims().subject("future-user")
            .notBeforeTime(Date.from(Instant.now().plusSeconds(600))));
        for (String credential : List.of("", "malformed", expired, badSignature, future)) {
            var request = post(path, STREAM);
            if (!credential.isEmpty()) request.header("Authorization", "Bearer " + credential);
            var response = send(request);
            assertThat(response.statusCode()).isEqualTo(401);
            assertThat(response.headers().firstValue("WWW-Authenticate").orElseThrow()).startsWith("Bearer");
        }
        assertThat(requests).isEmpty();
        assertThat(output.receive(100, TOPIC)).isNull();
    }

    @ParameterizedTest
    @ValueSource(strings = {MESSAGES, COUNT})
    void noConfiguredKeyIsALocalError(String path) throws Exception {
        doReturn(null).when(keys).getNextApiKey();
        assertJson(send(authenticated(path, STREAM)), 500,
            "{\"type\":\"error\",\"error\":{\"type\":\"api_error\",\"message\":\"No Anthropic API key configured\"}}");
        assertThat(requests).isEmpty();
        assertThat(output.receive(100, TOPIC)).isNull();
    }

    @Test
    void countTokensForwardsJsonAndRotatesKeysWithoutPublishing() throws Exception {
        String body = "{\"model\":\"測試\",\"stream\":true}";
        String result = "{\"input_tokens\":17}";
        responder = exchange -> respond(exchange, 200, "application/json", result);
        String[] aliases = new String[3];
        for (int i = 0; i < aliases.length; i++) {
            assertJson(send(authenticated(COUNT, body)), 200, result);
            aliases[i] = assertForwarded(COUNT, body, "2023-06-01");
        }
        assertThat(aliases[0]).isNotEqualTo(aliases[1]).isEqualTo(aliases[2]);
        assertThat(output.receive(100, TOPIC)).isNull();
    }

    @ParameterizedTest
    @ValueSource(strings = {MESSAGES, COUNT})
    void preservesRateLimitError(String path) throws Exception {
        responder = exchange -> respond(exchange, 429, "application/json", ERROR);
        assertJson(send(authenticated(path, "{}")), 429, ERROR);
        String alias = assertRetriedOnce(path, "{}");
        assertThat(output.receive(100, TOPIC)).isNull();
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "false", "null", "{}", "[]", "\"false\""})
    void forwardsJsonWithoutRewritingStreamField(String stream) throws Exception {
        String body = "{ \"model\":\"測試\", \"extra\":[null, 1]" + (stream.isEmpty() ? "" : ", \"stream\":" + stream) + " }";
        responder = exchange -> respond(exchange, 200, "application/json", JSON);
        assertJson(send(authenticated(MESSAGES, body).header("Anthropic-Version", "test-version")), 200, JSON);
        String alias = assertForwarded(MESSAGES, body, "test-version");
        assertTokens(usage(false, "success", alias));
    }

    /**
     * 先讓甲的串流停在第一個事件，再由乙完成 JSON 請求。兩個身分的用量按相反順序發布，
     * 若誤用最後登入者、請求自填的 ID 或 JWT 其他欄位，任一筆事件都會比對失敗。
     */
    @Test
    void attributesOverlappingRequestsToTheirVerifiedSubjects() throws Exception {
        var resume = new CountDownLatch(1);
        String streamBody = "{\"stream\":true,\"metadata\":{\"user_id\":\"body-decoy\"}}";
        String jsonBody = "{\"stream\":false,\"metadata\":{\"user_id\":\"body-decoy\"}}";
        responder = exchange -> {
            String id = exchange.getRequestHeaders().getFirst("anthropic-request-tag");
            exchange.getResponseHeaders().set("request-id", id);
            if ("req-json".equals(id)) {
                respond(exchange, 200, "application/json", JSON);
                return;
            }
            exchange.getResponseHeaders().set("Content-Type", "text/event-stream");
            exchange.sendResponseHeaders(200, 0);
            var stream = exchange.getResponseBody();
            stream.write(("event: message_start\ndata: " + START + "\n\n").getBytes(UTF_8));
            stream.flush();
            try {
                if (resume.await(8, TimeUnit.SECONDS)) {
                    stream.write(("event: message_delta\ndata: " + DELTA + "\n\n").getBytes(UTF_8));
                }
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
            }
        };

        var request = asUser(streamBody, "tenant-a|001", "req-stream").build();
        var response = client.send(request, HttpResponse.BodyHandlers.ofInputStream());
        assertSse(response);
        try (var reader = new BufferedReader(new InputStreamReader(response.body(), UTF_8))) {
            assertThat(reader.readLine()).isEqualTo("event:message_start");
            assertThat(reader.readLine()).isEqualTo("data: " + START);
            assertThat(reader.readLine()).isEmpty();
            String streamAlias = assertForwarded(MESSAGES, streamBody, "2023-06-01");

            assertJson(send(asUser(jsonBody, "tenant-b|002", "req-json")), 200, JSON);
            String jsonAlias = assertForwarded(MESSAGES, jsonBody, "2023-06-01");
            assertTokens(usage(false, "success", jsonAlias, "req-json", "tenant-b|002"));

            resume.countDown();
            assertThat(reader.readLine()).isEqualTo("event:message_delta");
            assertThat(reader.readLine()).isEqualTo("data: " + DELTA);
            assertThat(reader.readLine()).isEmpty();
            assertThat(reader.readLine()).isNull();
            assertTokens(usage(true, "success", streamAlias, "req-stream", "tenant-a|001"));
        } finally {
            resume.countDown();
        }
    }

    private HttpRequest.Builder asUser(String body, String subject, String requestTag) throws Exception {
        String jwt = issuer.local(issuer.claims().subject(subject));
        return post(MESSAGES, body).header("Authorization", "Bearer " + jwt)
            .header("X-User-Id", "header-decoy")
            .header("Anthropic-Request-Tag", requestTag);
    }

    @Test
    void errorEventKeepsVerifiedSubject() throws Exception {
        responder = exchange -> respond(exchange, 400, "application/json", ERROR);
        assertJson(send(asUser("{}", "000072", "req-error")), 400, ERROR);
        String alias = assertForwarded(MESSAGES, "{}", "2023-06-01");
        usage(false, "error", alias, "req-test", "000072");
    }

    /** 以合成資料重現 OmniHubs 樣本，確認同一把金鑰簽發的 ID Token 不能用來呼叫代理。 */
    @ParameterizedTest
    @ValueSource(strings = {"access", "access-expanded", "id"})
    void requiresExplicitTypeForOmniHubsSamples(String kind) throws Exception {
        String aud = TestJwtIssuer.CLIENT_ID;
        Instant now = Instant.now().minusSeconds(10);
        boolean id = kind.equals("id");
        String sub = "fixture-" + kind;
        var claims = new JWTClaimsSet.Builder().issuer("https://auth-dev.omnihubs.cloud")
            .subject(sub).jwtID("id-" + kind).issueTime(Date.from(now))
            .expirationTime(Date.from(now.plusSeconds(id ? 1800 : 3600)));
        if (id) {
            claims.audience(aud).claim("azp", aud).claim("auth_time", now.getEpochSecond())
                .claim("nonce", "test").claim("sid", "fixture");
        } else {
            var scopes = kind.equals("access") ? List.of("project.read")
                : List.of("project.read", "workspace", "workspace.readonly");
            claims.notBeforeTime(Date.from(now)).claim("role", "fixture").claim("scope", scopes);
        }
        var fields = claims.build().toJSONObject();
        // Nimbus 會把單一 audience 縮成字串。保留 OmniHubs access token 實際使用的陣列。
        if (!id) {
            fields.put("aud", List.of(aud));
        }
        String jwt = issuer.local(fields, null);
        var parsed = JWSObject.parse(jwt);
        assertThat(parsed.getHeader().getType()).isNull();
        assertThat(mapper.readTree(parsed.getPayload().toString()).path("aud").isArray()).isEqualTo(!id);
        assertRejectedBeforeProxying(jwt);
        if (id) {
            return;
        }
        // 同一份 Access Token 內容由發行方標明用途後，才允許轉送。
        jwt = issuer.local(fields, "at+jwt");
        responder = exchange -> respond(exchange, 200, "application/json", JSON);
        var result = send(post(MESSAGES, "{}").header("Authorization", "Bearer " + jwt));
        assertJson(result, 200, JSON);
        assertTokens(usage(false, "success", assertForwarded(MESSAGES, "{}", "2023-06-01"), "req-test", sub));
    }

    /** 即便簽章及用途正確，也不能代其他 OAuth client 轉送請求。 */
    @Test
    void requiresGateCliAudience() throws Exception {
        var fields = issuer.claims().subject("fixture").build().toJSONObject();
        fields.remove("aud");
        assertRejectedBeforeProxying(issuer.local(fields, "at+jwt"));
        fields.put("aud", null);
        assertRejectedBeforeProxying(issuer.local(fields, "at+jwt"));
        fields.put("aud", 123);
        assertRejectedBeforeProxying(issuer.local(fields, "at+jwt"));
        fields.put("aud", "another-client");
        assertRejectedBeforeProxying(issuer.local(fields, "at+jwt"));
        fields.put("aud", List.of("another-client", "gate-cli-test-other"));
        assertRejectedBeforeProxying(issuer.local(fields, "at+jwt"));

        fields.put("aud", List.of("another-client", TestJwtIssuer.CLIENT_ID));
        responder = exchange -> respond(exchange, 200, "application/json", JSON);
        var request = post(COUNT, "{}").header("Authorization", "Bearer " + issuer.local(fields, "at+jwt"));
        assertJson(send(request), 200, JSON);
        assertForwarded(COUNT, "{}", "2023-06-01");
        assertThat(output.receive(100, TOPIC)).isNull();
    }

    @Test
    void rejectsAmbiguousTokensBeforeProxying() throws Exception {
        var claims = issuer.claims().subject("fixture").build().toJSONObject();
        assertRejectedBeforeProxying(issuer.local(claims, null));
        assertRejectedBeforeProxying(issuer.local(claims, "JWT"));
        claims.put("scope", List.of("project.readonly"));
        assertRejectedBeforeProxying(issuer.local(claims, null));
        claims.put("scope", List.of("project.read", 42));
        assertRejectedBeforeProxying(issuer.local(claims, null));
        claims.put("scope", "project.read");
        assertRejectedBeforeProxying(issuer.local(claims, "JWT"));
        assertRejectedBeforeProxying(issuer.local(claims, "id+jwt"));
        claims.put("nonce", "test");
        assertRejectedBeforeProxying(issuer.local(claims, null));
        claims.remove("nonce");
        claims.put("token_use", "id");
        assertRejectedBeforeProxying(issuer.local(claims, "JWT"));
        assertRejectedBeforeProxying(issuer.local(claims, "at+jwt"));
        claims.remove("token_use");
        claims.remove("exp");
        assertRejectedBeforeProxying(issuer.local(claims, "at+jwt"));
        assertRejectedBeforeProxying("opaque-refresh-token");
        if (Boolean.getBoolean("gate.test.mockAuth")) {
            String generic = issuer.mockToken("fixture", mapper);
            assertThat(JWSObject.parse(generic).getHeader().getType().toString()).isEqualTo("JWT");
            assertRejectedBeforeProxying(generic);
        }
    }

    @Test
    void acceptsAccessTokenMediaType() throws Exception {
        var claims = issuer.claims().subject("fixture").build().toJSONObject();
        var jwt = issuer.local(claims, "application/at+jwt");
        responder = exchange -> respond(exchange, 200, "application/json", JSON);
        assertJson(send(post(COUNT, "{}").header("Authorization", "Bearer " + jwt)), 200, JSON);
        assertForwarded(COUNT, "{}", "2023-06-01");
        assertThat(output.receive(100, TOPIC)).isNull();
    }

    private void assertRejectedBeforeProxying(String jwt) throws Exception {
        responder = exchange -> respond(exchange, 200, "application/json", JSON);
        for (String path : List.of(MESSAGES, COUNT)) {
            var response = send(post(path, "{}").header("Authorization", "Bearer " + jwt));
            assertThat(response.statusCode()).as(path).isEqualTo(401);
            assertThat(response.headers().firstValue("WWW-Authenticate").orElseThrow()).startsWith("Bearer");
        }
        assertThat(requests).isEmpty();
        assertThat(output.receive(100, TOPIC)).isNull();
    }

    private static Stream<Arguments> subjectCases() {
        return Stream.of("absent", "null", "empty", "blank", "numeric")
            .flatMap(kind -> Stream.of(Arguments.of(kind, MESSAGES, false),
                Arguments.of(kind, MESSAGES, true), Arguments.of(kind, COUNT, false)));
    }

    /**
     * 記錄目前的身分歸屬行為。簽章有效但 sub 缺漏時，不得改採 JWT 的 user_id 或請求自填的 ID。
     * 若日後改為強制要求非空字串，應同步更新這些案例的狀態碼、上游呼叫及事件數。
     */
    @ParameterizedTest
    @MethodSource("subjectCases")
    void recordsCurrentSubjectConversion(String kind, String path, boolean streaming) throws Exception {
        var claims = issuer.claims();
        String expected = switch (kind) {
            case "absent" -> null;
            case "null" -> {
                claims.claim("sub", null);
                yield null;
            }
            case "empty" -> {
                claims.subject("");
                yield "";
            }
            case "blank" -> {
                claims.subject("  ");
                yield "  ";
            }
            case "numeric" -> {
                claims.claim("sub", 123);
                yield "123";
            }
            default -> throw new IllegalArgumentException(kind);
        };
        String body = """
            {"stream":%s,"metadata":{"user_id":"body-decoy"}}""".formatted(streaming);
        String frames = "event: message_start\ndata: " + START + "\n\nevent: message_delta\ndata: " + DELTA + "\n\n";
        responder = exchange -> respond(exchange, 200, streaming ? "text/event-stream" : "application/json",
            streaming ? frames : JSON);
        var request = post(path, body).header("Authorization", "Bearer " + issuer.local(claims))
            .header("X-User-Id", "header-decoy");
        var response = send(request);
        if (streaming) {
            assertSse(response);
            assertThat(response.body()).isEqualTo(frames.replace("event: ", "event:"));
        } else {
            assertJson(response, 200, JSON);
        }
        String alias = assertForwarded(path, body, "2023-06-01");
        if (COUNT.equals(path)) {
            assertThat(output.receive(100, TOPIC)).isNull();
        } else {
            assertTokens(usage(streaming, "success", alias, "req-test", expected));
        }
    }

    @Test
    void missingUsageDoesNotChangeTheResponse() throws Exception {
        String body = "{\"id\":\"msg_no_usage\"}";
        responder = exchange -> respond(exchange, 200, "application/json", body);
        assertJson(send(authenticated(MESSAGES, "{}")), 200, body);
        var event = usage(false, "success", assertForwarded(MESSAGES, "{}", "2023-06-01"));
        assertThat(event.path("response_id").asString()).isEqualTo("msg_no_usage");
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void failedPublicationDoesNotRetryOrChangeJson(boolean exception) throws Exception {
        if (exception) {
            doThrow(new IllegalStateException("test")).when(bridge).send(eq("usageEvent-out-0"), any());
        } else {
            doReturn(false).when(bridge).send(eq("usageEvent-out-0"), any());
        }
        responder = exchange -> respond(exchange, 200, "application/json", JSON);
        assertJson(send(authenticated(MESSAGES, "{}")), 200, JSON);
        assertForwarded(MESSAGES, "{}", "2023-06-01");
        verify(bridge).send(eq("usageEvent-out-0"), any());
        assertThat(output.receive(100, TOPIC)).isNull();
    }

    @Test
    void retryReturnsOnlyTheSuccessfulSecondResponse() throws Exception {
        responder = exchange -> {
            if (requests.size() == 1) {
                respond(exchange, 429, "application/json", ERROR);
            } else {
                respond(exchange, 200, "application/json", JSON);
            }
        };
        assertJson(send(authenticated(MESSAGES, "{}")), 200, JSON);
        assertTokens(usage(false, "success", assertRetriedOnce(MESSAGES, "{}")));
    }

    @Test
    void rejectedPublicationDoesNotAppendAnErrorToSse() throws Exception {
        doThrow(new IllegalStateException("test")).when(bridge).send(eq("usageEvent-out-0"), any());
        responder = exchange -> respond(exchange, 200, "text/event-stream", "event: ping\ndata: {}\n\n");
        var response = send(authenticated(MESSAGES, STREAM));
        assertSse(response);
        assertThat(response.body()).isEqualTo("event:ping\ndata: {}\n\n");
        assertForwarded(MESSAGES, STREAM, "2023-06-01");
        verify(bridge).send(eq("usageEvent-out-0"), any());
        assertThat(output.receive(100, TOPIC)).isNull();
    }

    @Test
    void unrelatedRoutesAreNeverProxied() throws Exception {
        var wrongPath = send(authenticated(MESSAGES + "/extra", "{}"));
        // 現行全域例外處理器將 NoResourceFoundException 映射成 500。
        assertThat(wrongPath.statusCode()).isEqualTo(500);
        assertThat(mapper.readTree(wrongPath.body()).at("/error/type").asString()).isEqualTo("api_error");
        for (String path : List.of(MESSAGES, COUNT)) {
            var wrongMethod = send(authenticated(path, "{}").GET());
            assertThat(wrongMethod.statusCode()).isEqualTo(500);
        }
        assertThat(requests).isEmpty();
        assertThat(output.receive(100, TOPIC)).isNull();
    }

    @Test
    void reportsUpstreamStreamRejectionAsOneSseDataEvent() throws Exception {
        responder = exchange -> respond(exchange, 429, "application/json", ERROR);
        var response = send(authenticated(MESSAGES, STREAM));
        assertSse(response);
        assertThat(response.body()).isEqualTo("data: " + ERROR + "\n\n");
        assertRetriedOnce(MESSAGES, STREAM);
        assertThat(output.receive(100, TOPIC)).isNull();
    }

    @Test
    void openAiJsonForwardsOnlyServerCredentialAndPublishesSanitizedUsage() throws Exception {
        String requestBody = "{\"model\":\"gpt-test\",\"input\":\"SYNTHETIC_PRIVATE_PROMPT\"}";
        String responseBody = "{\"id\":\"resp-test\",\"model\":\"gpt-test\",\"output_text\":\"SYNTHETIC_PRIVATE_OUTPUT\",\"usage\":{\"input_tokens\":15000,\"input_tokens_details\":{\"cached_tokens\":12000},\"output_tokens\":800,\"output_tokens_details\":{\"reasoning_tokens\":300},\"future_usage\":{\"future_count\":23,\"free_text\":\"SYNTHETIC_PRIVATE_USAGE_TEXT\"},\"api_key\":\"test-openai-secret\",\"service_tier\":\"default\"}}";
        responder = exchange -> respond(exchange, 200, "application/json", responseBody);
        assertJson(send(authenticated("/v1/responses", requestBody)), 200, responseBody);
        var forwarded = requests.remove();
        assertThat(forwarded.uri().toString()).isEqualTo("/v1/responses");
        assertThat(new String(forwarded.body(), UTF_8)).isEqualTo(requestBody);
        assertThat(forwarded.headers().getFirst("Authorization")).isEqualTo("Bearer test-openai-secret");
        assertThat(forwarded.headers().getFirst("x-api-key")).isNull();
        assertThat(forwarded.headers().getFirst("Cookie")).isNull();
        assertThat(forwarded.headers().getFirst("OpenAI-Project")).isNull();
        var data = usage(false, "success", "openai-test", "req-test");
        assertThat(data.path("provider").asString()).isEqualTo("openai");
        assertThat(data.path("response_id").asString()).isEqualTo("resp-test");
        assertThat(data.path("input_tokens").asInt()).isEqualTo(15000);
        assertThat(data.path("output_tokens").asInt()).isEqualTo(800);
        assertThat(data.path("cache_read_tokens").asInt()).isEqualTo(12000);
        assertThat(data.path("reasoning_tokens").asInt()).isEqualTo(300);
        assertThat(data.toString()).doesNotContain("SYNTHETIC_PRIVATE_PROMPT", "SYNTHETIC_PRIVATE_OUTPUT", "SYNTHETIC_PRIVATE_USAGE_TEXT", "test-openai-secret");
        assertThat(data.path("raw_usage").path("output_tokens_details").path("reasoning_tokens").asInt()).isEqualTo(300);
        assertThat(data.path("raw_usage").path("future_usage").path("future_count").asInt()).isEqualTo(23);
        assertThat(data.path("raw_usage").path("service_tier").asString()).isEqualTo("default");
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void openAi429PreservesSafeHeadersAndPublishesNoUsage(boolean stream) throws Exception {
        responder = exchange -> {
            exchange.getResponseHeaders().set("Retry-After", "3");
            exchange.getResponseHeaders().set("x-request-id", "req-429");
            respond(exchange, 429, "application/json", "{\"error\":{\"type\":\"rate_limit_error\"}}");
        };
        var response = send(authenticated("/v1/responses", stream
            ? "{\"model\":\"gpt-test\",\"stream\":true}" : "{\"model\":\"gpt-test\"}"));
        assertThat(response.statusCode()).isEqualTo(429);
        assertThat(response.headers().firstValue("Retry-After").orElseThrow()).isEqualTo("3");
        assertThat(response.headers().firstValue("x-request-id").orElseThrow()).isEqualTo("req-429");
        assertThat(response.body()).contains("rate_limit_error");
        assertThat(requests).hasSize(1);
        assertThat(output.receive(100, TOPIC)).isNull();
    }

    @Test
    void openAiDoesNotFollowRedirectOrForwardCredentialToAnotherHost() throws Exception {
        responder = exchange -> {
            exchange.getResponseHeaders().set("Location", "http://127.0.0.1:1/credential-sink");
            respond(exchange, 302, "application/json", "{}");
        };
        var response = send(authenticated("/v1/responses", "{\"model\":\"gpt-test\"}"));
        assertThat(response.statusCode()).isEqualTo(302);
        assertThat(requests).hasSize(1);
        assertThat(requests.peek().uri().toString()).isEqualTo("/v1/responses");
        assertThat(requests.peek().headers().getFirst("Authorization")).isEqualTo("Bearer test-openai-secret");
        usage(false, "error", "openai-test", "req-test");
    }

    @Test
    void openAiUsageRejectsFractionalAndNegativeCountsButKeepsRawNumbers() throws Exception {
        String responseBody = "{\"id\":\"resp-invalid-counts\",\"model\":\"gpt-test\",\"usage\":{\"input_tokens\":1.5,\"output_tokens\":-2,\"custom_metric\":9}}";
        responder = exchange -> respond(exchange, 200, "application/json", responseBody);
        assertJson(send(authenticated("/v1/responses", "{}")), 200, responseBody);
        var data = usage(false, "success", "openai-test", "req-test");
        assertThat(data.path("input_tokens").isMissingNode()).isTrue();
        assertThat(data.path("output_tokens").isMissingNode()).isTrue();
        assertThat(data.path("raw_usage").path("input_tokens").asDouble()).isEqualTo(1.5);
        assertThat(data.path("raw_usage").path("output_tokens").asInt()).isEqualTo(-2);
        assertThat(data.path("raw_usage").path("custom_metric").asInt()).isEqualTo(9);
    }

    @Test
    void openAiSendsFirstEventBeforeUpstreamCompletes() throws Exception {
        var firstSent = new CountDownLatch(1);
        var allowCompletion = new CountDownLatch(1);
        responder = exchange -> {
            exchange.getResponseHeaders().set("Content-Type", "text/event-stream");
            exchange.getResponseHeaders().set("x-request-id", "req-live-sse");
            exchange.sendResponseHeaders(200, 0);
            try (var stream = exchange.getResponseBody()) {
                stream.write("event: response.created\ndata: {\"type\":\"response.created\"}\n\n".getBytes(UTF_8));
                stream.flush();
                firstSent.countDown();
                if (allowCompletion.await(5, TimeUnit.SECONDS)) {
                    stream.write("event: response.completed\ndata: {\"type\":\"response.completed\",\"response\":{\"id\":\"resp-live\",\"model\":\"gpt-test\",\"usage\":{\"input_tokens\":3,\"output_tokens\":1}}}\n\n".getBytes(UTF_8));
                    stream.flush();
                }
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
            }
        };
        var response = client.sendAsync(authenticated("/v1/responses", "{\"stream\":true}").build(),
            HttpResponse.BodyHandlers.ofInputStream()).get(5, TimeUnit.SECONDS);
        try (var reader = new BufferedReader(new InputStreamReader(response.body(), UTF_8))) {
            assertThat(response.statusCode()).isEqualTo(200);
            assertThat(response.headers().firstValue("Content-Type").orElse("")).startsWith("text/event-stream");
            assertThat(response.headers().firstValue("x-request-id").orElse(null)).isEqualTo("req-live-sse");
            assertThat(reader.readLine()).isEqualTo("event:response.created");
            assertThat(reader.readLine()).isEqualTo("data: {\"type\":\"response.created\"}");
            assertThat(firstSent.await(1, TimeUnit.SECONDS)).isTrue();
            assertThat(allowCompletion.getCount()).isEqualTo(1);
            allowCompletion.countDown();
            while (reader.readLine() != null) { }
        } finally {
            allowCompletion.countDown();
        }
        assertThat(requests).hasSize(1);
        var data = usage(true, "success", "openai-test", "req-live-sse");
        assertThat(data.path("response_id").asString()).isEqualTo("resp-live");
        assertThat(data.path("request_id").asString()).isEqualTo("req-live-sse");
    }

    @Test
    void writesRealBinderSuccessEventsForLedgerReview() throws Exception {
        responder = exchange -> respond(exchange, 200, "application/json", JSON);
        assertJson(send(authenticated(MESSAGES, "{}")), 200, JSON);
        var anthropicRequest = requests.remove();
        assertThat(anthropicRequest.uri().toString()).isEqualTo(MESSAGES);
        Message<byte[]> anthropic = output.receive(3000, TOPIC);
        assertThat(anthropic).isNotNull();

        responder = exchange -> respond(exchange, 200, "application/json",
            "{\"id\":\"resp-export\",\"model\":\"gpt-test\",\"usage\":{\"input_tokens\":12,\"output_tokens\":4,\"input_tokens_details\":{\"cached_tokens\":3}}}");
        assertJson(send(authenticated("/v1/responses", "{\"model\":\"gpt-test\"}")), 200,
            "{\"id\":\"resp-export\",\"model\":\"gpt-test\",\"usage\":{\"input_tokens\":12,\"output_tokens\":4,\"input_tokens_details\":{\"cached_tokens\":3}}}");
        var openAiRequest = requests.remove();
        assertThat(openAiRequest.uri().toString()).isEqualTo("/v1/responses");
        Message<byte[]> openai = output.receive(3000, TOPIC);
        assertThat(openai).isNotNull();

        Path directory = Files.createTempDirectory(Path.of("/tmp"), "gate-v2-25-");
        writeBinderEvent(directory.resolve("anthropic.json"), anthropic);
        writeBinderEvent(directory.resolve("openai.json"), openai);
        assertThat(Files.readString(directory.resolve("anthropic.json"))).doesNotContain("test-alpha", "SYNTHETIC_PRIVATE_USAGE_TEXT");
        assertThat(Files.readString(directory.resolve("openai.json"))).doesNotContain("test-openai-secret", "SYNTHETIC_PRIVATE");
        System.out.println("GATE_USAGE_BINDER_EXPORT=" + directory);
    }

    private void writeBinderEvent(Path file, Message<byte[]> message) throws Exception {
        var event = mapper.createObjectNode();
        for (var header : message.getHeaders().entrySet()) {
            if (header.getKey().startsWith("ce-")) event.put(header.getKey(), String.valueOf(header.getValue()));
        }
        event.set("data", mapper.readTree(message.getPayload()));
        Files.writeString(file, mapper.writeValueAsString(event));
    }

    @ParameterizedTest
    @MethodSource("openAiStreamTerminals")
    void openAiStreamPublishesExactlyOneTerminalOrDisconnectEvent(String eventLine, String dataType, String expectedStatus)
            throws Exception {
        String response = "{\"id\":\"resp-stream\",\"model\":\"gpt-test\",\"status\":\"completed\",\"usage\":{\"input_tokens\":5,\"output_tokens\":2,\"api_key\":\"test-openai-secret\",\"prompt\":\"SYNTHETIC_PRIVATE_USAGE_TEXT\",\"future_metric\":4}}";
        String data = "{\"type\":\"" + dataType + "\",\"response\":" + response + "}";
        String frame = (eventLine == null ? "" : "event: " + eventLine + "\n") + "data: " + data + "\n\n";
        responder = exchange -> respond(exchange, 200, "text/event-stream", frame);
        var result = send(authenticated("/v1/responses", "{\"model\":\"gpt-test\",\"stream\":true}"));
        assertSse(result);
        assertThat(result.body()).contains("data: " + data);
        var event = usage(true, expectedStatus, "openai-test", "req-test");
        assertThat(event.path("provider").asString()).isEqualTo("openai");
        assertThat(event.toString()).doesNotContain("test-openai-secret", "SYNTHETIC_PRIVATE_USAGE_TEXT");
        assertThat(event.path("raw_usage").path("future_metric").asInt()).isEqualTo(4);
        assertThat(output.receive(100, TOPIC)).isNull();
    }

    private static Stream<Arguments> openAiStreamTerminals() {
        return Stream.of(
            Arguments.of("response.completed", "response.completed", "success"),
            Arguments.of("response.failed", "response.failed", "error"),
            Arguments.of("response.incomplete", "response.incomplete", "incomplete"),
            Arguments.of(null, "response.completed", "success"),
            Arguments.of("response.created", "response.created", "upstream_disconnected"));
    }

    @Test
    void forwardsFirstEventBeforeUpstreamFinishes() throws Exception {
        var proceed = new CountDownLatch(1);
        responder = exchange -> {
            exchange.getResponseHeaders().set("Content-Type", "text/event-stream");
            exchange.sendResponseHeaders(200, 0);
            var stream = exchange.getResponseBody();
            stream.write(("event: message_start\ndata: " + START + "\n\n").getBytes(UTF_8));
            stream.flush();
            try {
                if (proceed.await(6, TimeUnit.SECONDS)) {
                    stream.write(("event: message_delta\ndata: " + DELTA + "\n\n").getBytes(UTF_8));
                }
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
            }
        };
        try {
            var request = authenticated(MESSAGES, STREAM).build();
            var response = client.send(request, HttpResponse.BodyHandlers.ofInputStream());
            assertSse(response);
            try (var reader = new BufferedReader(new InputStreamReader(response.body(), UTF_8))) {
                assertThat(reader.readLine()).isEqualTo("event:message_start");
                assertThat(reader.readLine()).isEqualTo("data: " + START);
                assertThat(reader.readLine()).isEmpty();
                assertThat(output.receive(50, TOPIC)).isNull();
                proceed.countDown();
                assertThat(reader.readLine()).isEqualTo("event:message_delta");
                assertThat(reader.readLine()).isEqualTo("data: " + DELTA);
                assertThat(reader.readLine()).isEmpty();
                assertThat(reader.readLine()).isNull();
            }
            assertTokens(usage(true, "success", assertForwarded(MESSAGES, STREAM, "2023-06-01")));
        } finally {
            proceed.countDown();
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"compact", "multiline", "bom", "split"})
    void handlesSseFramingAndPreservesUnknownEvents(String variant) throws Exception {
        String first = "event: message_start\r\ndata: " + START + "\r\n\r\n";
        String multiline = START.replace(",\"message\"", ",\n\"message\"");
        String frame = switch (variant) {
            case "compact" -> first.replace("data: ", "data:");
            case "multiline" -> first.replace(START, multiline.replace("\n", "\r\ndata: "));
            case "bom" -> "\uFEFF" + first;
            default -> first;
        };
        String tail = ": keepalive\n\nevent: custom\ndata: opaque\n\nevent: message_delta\ndata: " + DELTA
            + "\n\ndata: [DONE]\n\nevent: incomplete\ndata: partial";
        responder = exchange -> {
            exchange.getResponseHeaders().set("Content-Type", "text/event-stream");
            exchange.sendResponseHeaders(200, 0);
            var stream = exchange.getResponseBody();
            byte[] bytes = (frame + tail).getBytes(UTF_8);
            // 在第一個中文字的 UTF-8 位元組之間切開，驗證跨區塊解碼。
            int split = frame.substring(0, frame.indexOf('測')).getBytes(UTF_8).length + 1;
            stream.write(bytes, 0, split);
            stream.flush();
            stream.write(bytes, split, bytes.length - split);
        };
        var response = send(authenticated(MESSAGES, STREAM));
        assertSse(response);
        String data = variant.equals("multiline") ? multiline.replace("\n", "\ndata: ") : START;
        assertThat(response.body()).isEqualTo("event:message_start\ndata: " + data
            + "\n\nevent:custom\ndata: opaque\n\nevent:message_delta\ndata: " + DELTA + "\n\ndata: [DONE]\n\n");
        assertTokens(usage(true, "success", assertForwarded(MESSAGES, STREAM, "2023-06-01")));
    }

    @Test
    @ExtendWith(OutputCaptureExtension.class)
    void upstreamBodyStaysOutOfLogs(CapturedOutput logs) throws Exception {
        String rejection = "{\"type\":\"error\",\"error\":{\"message\":\"private-marker\"}}";
        responder = exchange -> respond(exchange, 400, "application/json", rejection);
        assertJson(send(authenticated(MESSAGES, "{}")), 400, rejection);
        usage(false, "error", assertForwarded(MESSAGES, "{}", "2023-06-01"));
        assertThat(logs.getAll()).contains("Anthropic 上游回傳非成功狀態", "status=400")
            .doesNotContain("private-marker", "test-alpha", "test-beta", "Bearer ");
    }

    @Test
    void publicTelemetryIsDiscardedLocally() throws Exception {
        var response = send(post("/api/event_logging/batch", "{}"));
        assertThat(response.statusCode()).isEqualTo(200);
        assertThat(response.body()).isEmpty();
        assertThat(requests).isEmpty();
        assertThat(output.receive(100, TOPIC)).isNull();
    }

    @ParameterizedTest
    @ValueSource(strings = {MESSAGES, COUNT})
    void transportFailureIsAGatewayError(String path) throws Exception {
        // 上游在送出任何 HTTP 標頭前關閉連線。
        responder = HttpExchange::close;
        var response = send(authenticated(path, "{}"));
        assertThat(response.statusCode()).isEqualTo(502);
        assertThat(response.headers().firstValue("Content-Type").orElseThrow()).startsWith("application/json");
        var error = mapper.readTree(response.body());
        assertThat(error.path("type").asString()).isEqualTo("error");
        assertThat(error.at("/error/type").asString()).isEqualTo("api_error");
        String alias = assertForwarded(path, "{}", "2023-06-01");
        if (path.equals(MESSAGES)) {
            var event = usage(false, "error", alias, null);
            assertThat(event.path("error_type").asString()).isEqualTo("gateway_error");
        } else {
            assertThat(output.receive(100, TOPIC)).isNull();
        }
    }

    @Test
    void disconnectAfterFirstEventEndsStreamAndPublishesOnce() throws Exception {
        var disconnected = new CountDownLatch(1);
        var finished = new CountDownLatch(1);
        responder = exchange -> {
            exchange.getResponseHeaders().set("Content-Type", "text/event-stream");
            exchange.sendResponseHeaders(200, 0);
            var stream = exchange.getResponseBody();
            try {
                stream.write(("event: message_start\ndata: " + START + "\n\n").getBytes(UTF_8));
                stream.flush();
                if (disconnected.await(5, TimeUnit.SECONDS)) {
                    // 用有限的後續事件觸發寫入。上游可正常結束，也可能先收到斷線。
                    byte[] frame = ("event: ping\ndata: " + "x".repeat(4096) + "\n\n").getBytes(UTF_8);
                    for (int i = 0; i < 40; i++) {
                        stream.write(frame);
                        stream.flush();
                        Thread.sleep(15);
                    }
                }
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
            } finally {
                finished.countDown();
            }
        };
        var request = authenticated(MESSAGES, STREAM).build();
        var response = client.send(request, HttpResponse.BodyHandlers.ofInputStream());
        try (var reader = new BufferedReader(new InputStreamReader(response.body(), UTF_8))) {
            assertThat(reader.readLine()).isEqualTo("event:message_start");
            assertThat(reader.readLine()).isEqualTo("data: " + START);
        } finally {
            disconnected.countDown();
        }
        assertThat(finished.await(5, TimeUnit.SECONDS)).isTrue();
        var data = usage(true, "client_disconnected", assertForwarded(MESSAGES, STREAM, "2023-06-01"));
        assertThat(data.path("input_tokens").asInt()).isEqualTo(13);
        responder = exchange -> respond(exchange, 200, "application/json", "{}");
        assertJson(send(authenticated(COUNT, "{}")), 200, "{}");
        assertForwarded(COUNT, "{}", "2023-06-01");
    }

    private void assertSse(HttpResponse<?> response) {
        assertThat(response.statusCode()).isEqualTo(200);
        assertThat(response.headers().firstValue("Content-Type").orElseThrow()).startsWith("text/event-stream");
    }

    private JsonNode usage(boolean stream, String status, String alias) {
        return usage(stream, status, alias, "req-test");
    }

    private JsonNode usage(boolean stream, String status, String alias, String requestId) {
        return usage(stream, status, alias, requestId, "test-user");
    }

    private JsonNode usage(boolean stream, String status, String alias, String requestId, String expectedSubject) {
        var message = output.receive(3000, TOPIC);
        assertThat(message).isNotNull();
        var headers = message.getHeaders();
        assertThat(headers.get("ce-type")).isEqualTo("io.github.samzhu.gate.usage");
        assertThat(headers.get("ce-specversion")).isEqualTo("1.0");
        assertThat(headers.get("ce-source").toString()).isEqualTo("/gate/usage");
        assertThat(headers.get("ce-subject")).isEqualTo(expectedSubject);
        assertThat(headers.get("ce-datacontenttype").toString()).isEqualTo("application/json");
        var data = mapper.readTree(message.getPayload());
        if (expectedSubject == null) {
            assertThat(data.path("user_id").isMissingNode() || data.path("user_id").isNull()).isTrue();
        } else {
            assertThat(data.path("user_id").isString()).isTrue();
            assertThat(data.path("user_id").asString()).isEqualTo(expectedSubject);
        }
        assertThat(data.toString()).doesNotContain("claim-decoy", "header-decoy", "body-decoy", "fixture@example.invalid");
        assertThat(data.path("key_alias").asString()).isEqualTo(alias);
        assertThat(data.path("status").asString()).isEqualTo(status);
        assertThat(data.path("stream").asBoolean()).isEqualTo(stream);
        if (requestId != null) {
            assertThat(data.path("request_id").asString()).isEqualTo(requestId);
        } else {
            assertThat(data.path("request_id").isMissingNode() || data.path("request_id").isNull()).isTrue();
        }
        assertThat(data.path("trace_id").asString()).isNotBlank().isEqualTo(headers.get("ce-id"));
        assertThat(Instant.parse(data.path("event_time").asString())).isEqualTo(Instant.parse(headers.get("ce-time").toString()));
        assertThat(data.toString()).doesNotContain("test-alpha", "test-beta", "client-key", "Bearer ");
        assertThat(output.receive(100, TOPIC)).isNull();
        return data;
    }

    private void assertTokens(JsonNode data) {
        assertThat(data.path("model").asString()).isEqualTo("測試");
        assertThat(data.path("response_id").asString()).isEqualTo("msg_test");
        assertThat(data.path("stop_reason").asString()).isEqualTo("end_turn");
        assertThat(data.path("input_tokens").asInt()).isEqualTo(13);
        assertThat(data.path("output_tokens").asInt()).isEqualTo(3);
        assertThat(data.path("cache_creation_tokens").asInt()).isEqualTo(4);
        assertThat(data.path("cache_read_tokens").asInt()).isEqualTo(2);
        assertThat(data.path("provider").asString()).isEqualTo("anthropic");
        var raw = data.path("stream").asBoolean()
            ? data.path("raw_usage").path("message_start") : data.path("raw_usage");
        assertThat(raw.path("input_tokens").asInt()).isEqualTo(7);
        assertThat(data.toString()).doesNotContain("SYNTHETIC_PRIVATE_USAGE_TEXT", "test-alpha");
        if (data.path("stream").asBoolean()) {
            assertThat(raw.path("future_count").asInt()).isEqualTo(19);
        } else {
            assertThat(raw.path("future_usage").path("future_count").asInt()).isEqualTo(19);
        }
        assertThat(raw.path("service_tier").asString()).isEqualTo("standard");
    }
}
