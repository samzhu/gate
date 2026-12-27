package io.github.samzhu.gate;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.Proxy;
import java.net.ProxySelector;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.PosixFilePermission;
import java.time.Duration;
import java.time.Instant;
import java.util.Date;
import java.util.EnumSet;
import java.util.List;
import java.util.Set;

import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.parallel.Execution;
import org.junit.jupiter.api.parallel.ExecutionMode;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.cloud.stream.binder.test.EnableTestBinder;
import org.springframework.cloud.stream.binder.test.OutputDestination;
import org.springframework.http.HttpHeaders;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.assertj.core.api.Assertions.assertThat;

/** Opt-in real OpenAI smoke acceptance through Gate's HTTP entry point. */
@EnabledIfEnvironmentVariable(named = "GATE_LIVE27_KEY_FIFO", matches = ".+")
@EnableTestBinder
@ActiveProfiles("local")
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
    "server.address=127.0.0.1",
    "anthropic.api.keys[0].alias=live27-unused", "anthropic.api.keys[0].value=test-unused",
    "openai.api.key-alias=live27-openai", "openai.api.base-url=https://api.openai.com",
    "spring.cloud.stream.bindings.usageEvent-out-0.binder=test",
    "management.otlp.metrics.export.enabled=false"
})
@Execution(ExecutionMode.SAME_THREAD)
@ExtendWith(OutputCaptureExtension.class)
class Live27OpenAiAcceptanceTests {

    private static final String TOPIC = "llm-gateway-usage";
    private static final URI OPENAI_URI = URI.create("https://api.openai.com/v1/responses");
    private static final String ANSWER = "LIVE27_OK";
    private static final String PROMPT = "Reply with exactly LIVE27_OK and nothing else.";
    private static final String REQUEST = "{\"model\":\"gpt-4.1-mini\",\"input\":\"" + PROMPT
        + "\",\"store\":false,\"max_output_tokens\":32}";
    private static final String STREAM_REQUEST = "{\"model\":\"gpt-4.1-mini\",\"input\":\"" + PROMPT
        + "\",\"store\":false,\"stream\":true,\"max_output_tokens\":32}";
    private static HttpClient client;
    private static HttpServer jwksServer;
    private static TestJwtIssuer issuer;
    private static String jwt;
    private static String apiKey;

    @LocalServerPort int port;
    @Autowired OutputDestination output;
    @Autowired ObjectMapper mapper;

    @BeforeAll
    static void startLocalJwks() throws Exception {
        assertDirectOpenAiConnection();
        client = HttpClient.newBuilder().proxy(HttpClient.Builder.NO_PROXY)
            .followRedirects(HttpClient.Redirect.NEVER).build();
        jwksServer = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        issuer = new TestJwtIssuer(client);
        String jwks = issuer.publicKeys();
        jwksServer.createContext("/jwks", exchange -> {
            try (exchange) {
                byte[] body = jwks.getBytes(UTF_8);
                exchange.getResponseHeaders().set(HttpHeaders.CONTENT_TYPE, "application/json");
                exchange.sendResponseHeaders(200, body.length);
                exchange.getResponseBody().write(body);
            }
        });
        jwksServer.start();
        jwt = issuer.local(issuer.claims().subject("live27-user"));
    }

    private static void assertDirectOpenAiConnection() {
        ProxySelector selector = ProxySelector.getDefault();
        List<Proxy> proxies = selector == null ? List.of() : selector.select(OPENAI_URI);
        if (proxies.isEmpty() || proxies.stream().anyMatch(proxy -> proxy.type() != Proxy.Type.DIRECT)) {
            throw new IllegalStateException("LIVE27 requires a direct OpenAI connection");
        }
    }

    @DynamicPropertySource
    static void configureGate(DynamicPropertyRegistry registry) {
        if (jwksServer == null) return;
        registry.add("GATE_OAUTH_CLIENT_ID", () -> TestJwtIssuer.CLIENT_ID);
        registry.add("spring.security.oauth2.resourceserver.jwt.jwk-set-uri",
            () -> "http://127.0.0.1:" + jwksServer.getAddress().getPort() + "/jwks");
        registry.add("openai.api.api-key", Live27OpenAiAcceptanceTests::readApiKeyOnce);
    }

    @AfterAll
    static void stopLocalJwks() {
        if (jwksServer != null) jwksServer.stop(0);
    }

    @AfterEach
    void clearUsageEvents() {
        output.clear(TOPIC);
    }

    @Test
    void realJsonRequestReturnsAnswerAndOneSanitizedUsageEvent(CapturedOutput captured) throws Exception {
        HttpResponse<String> response = send(REQUEST);
        assertNoCredentials(response.body());
        assertNoCredentials(response.headers().map().toString());
        assertSafeCaptured(captured);
        assertThat(response.statusCode()).as("Gate JSON status").isEqualTo(200);
        assertThat(response.headers().firstValue("content-type").orElse("")).as("Gate JSON content type")
            .startsWith("application/json");
        JsonNode json = parse(response.body());
        assertThat(extractText(json)).as("OpenAI JSON answer").isEqualTo(ANSWER);
        assertUsageEvent(output.receive(10000, TOPIC), json, response, false, "success");
        assertThat(output.receive(100, TOPIC)).as("duplicate JSON usage event").isNull();
        printSummary("json", json.path("usage"), 1);
    }

    @Test
    void realSseRequestReturnsOrderedAnswerAndOneSanitizedUsageEvent(CapturedOutput captured) throws Exception {
        HttpResponse<String> response = send(STREAM_REQUEST);
        assertNoCredentials(response.body());
        assertNoCredentials(response.headers().map().toString());
        assertSafeCaptured(captured);
        assertThat(response.statusCode()).as("Gate SSE status").isEqualTo(200);
        assertThat(response.headers().firstValue("content-type").orElse("")).as("Gate SSE content type")
            .startsWith("text/event-stream");
        List<Frame> frames = parseFrames(response.body());
        List<String> names = frames.stream().map(Frame::event).toList();
        int created = names.indexOf("response.created");
        int delta = names.indexOf("response.output_text.delta");
        int completed = names.indexOf("response.completed");
        assertThat(created).as("response.created event").isGreaterThanOrEqualTo(0);
        assertThat(delta).as("response.output_text.delta event").isGreaterThan(created);
        assertThat(completed).as("response.completed event").isGreaterThan(delta);
        String answer = frames.stream().filter(frame -> "response.output_text.delta".equals(frame.event()))
            .map(frame -> parse(frame.data()).path("delta").asString()).reduce("", String::concat);
        assertThat(answer).as("OpenAI SSE answer").isEqualTo(ANSWER);
        JsonNode completedEvent = parse(frames.get(completed).data());
        JsonNode completedResponse = completedEvent.path("response");
        assertUsageEvent(output.receive(10000, TOPIC), completedResponse, response, true, "success");
        assertThat(output.receive(100, TOPIC)).as("duplicate SSE usage event").isNull();
        printSummary("sse", completedResponse.path("usage"), 1);
    }

    /** 驗證 CLI 能讀取臨時檔案，並將工具結果交回模型。 */
    @Test
    @EnabledIfEnvironmentVariable(named = "GATE_CODEX_CLI", matches = "true")
    void codexCliToolRoundTrip(@org.junit.jupiter.api.io.TempDir Path home, CapturedOutput captured) throws Exception {
        Path work = Files.createDirectory(home.resolve("work"));
        String expected = "GATE_" + java.util.UUID.randomUUID().toString().substring(0, 8);
        Files.writeString(work.resolve("probe.txt"), expected);
        Files.writeString(home.resolve("config.toml"), """
            model_provider = "gate"
            model = "gpt-5.4-mini"
            model_reasoning_effort = "low"
            web_search = "disabled"
            [model_providers.gate]
            name = "Gate"
            base_url = "http://127.0.0.1:%d/v1"
            wire_api = "responses"
            env_key = "GATE_ACCESS_TOKEN"
            requires_openai_auth = false
            supports_websockets = false
            request_max_retries = 0
            stream_max_retries = 0
            """.formatted(port));
        String prompt = "Run cat probe.txt exactly once. Reply only with the file contents, no formatting.";
        ProcessBuilder command = new ProcessBuilder("codex", "exec", "--ephemeral", "--json",
            "--skip-git-repo-check", "--sandbox", "read-only", prompt).directory(work.toFile());
        var env = command.environment();
        env.clear();
        env.put("PATH", System.getenv("PATH"));
        env.put("LANG", "en_US.UTF-8");
        env.put("HOME", home.toString());
        env.put("CODEX_HOME", home.toString());
        env.put("GATE_ACCESS_TOKEN", jwt);
        command.redirectError(ProcessBuilder.Redirect.DISCARD);
        Process cli = command.start();
        // 即使提示已由參數傳入，Codex 仍會等待標準輸入的結尾。
        cli.getOutputStream().close();
        try (var reader = cli.inputReader(UTF_8)) {
            var lines = java.util.concurrent.CompletableFuture.supplyAsync(() -> reader.lines().toList());
            if (!cli.waitFor(120, java.util.concurrent.TimeUnit.SECONDS)) {
                cli.destroyForcibly();
                throw new AssertionError("Codex CLI 逾時");
            }
            boolean tool = false, answer = false;
            for (String line : lines.get(5, java.util.concurrent.TimeUnit.SECONDS)) {
                assertNoCredentials(line);
                JsonNode row = parse(line);
                if ("error".equals(row.path("type").asString())) {
                    String message = row.path("message").asString();
                    for (String tag : List.of("401", "403", "400", "429", "quota", "unsupported", "model_not_found")) {
                        if (message.contains(tag)) System.out.println("CODEX error=" + tag);
                    }
                }
                if (!"item.completed".equals(row.path("type").asString())) continue;
                JsonNode item = row.path("item");
                if ("command_execution".equals(item.path("type").asString())) {
                    tool = expected.equals(item.path("aggregated_output").asString().strip());
                }
                if ("agent_message".equals(item.path("type").asString())) {
                    answer = expected.equals(item.path("text").asString().strip());
                }
            }
            assertThat(cli.exitValue()).as("Codex CLI").isZero();
            assertThat(tool).as("讀取合成資料").isTrue();
            assertThat(answer).as("最終回答").isTrue();
        } finally {
            if (cli.isAlive()) cli.destroyForcibly();
        }
        assertThat(audit.calls.size()).isEqualTo(2);
        for (int i = 0; i < 2; i++) {
            var call = audit.calls.get(i);
            assertThat(call.status()).isEqualTo(200);
            assertThat(call.requestId()).isNotBlank();
            assertThat(call.stream() && !call.store()).isTrue();
            assertThat(call.toolResult()).isEqualTo(i == 1);
            var message = output.receive(5000, TOPIC);
            assertThat(message).isNotNull();
            var data = mapper.readTree(message.getPayload());
            assertNoCredentials(data.toString());
            assertThat(data.toString().contains(expected) || data.toString().contains(prompt)).isFalse();
            assertThat(data.path("request_id").asString()).isEqualTo(call.requestId());
            assertThat(data.path("provider").asString()).isEqualTo("openai");
            assertThat(data.path("status").asString()).isEqualTo("success");
            assertThat(data.path("user_id").asString()).isEqualTo("live27-user");
            for (String field : List.of("input_tokens", "output_tokens")) {
                assertThat(data.path(field).isIntegralNumber()).isTrue();
                assertThat(data.path(field)).isEqualTo(data.path("raw_usage").path(field));
            }
            System.out.printf("CODEX round=%d input=%d output=%d request_id_match=true%n",
                i + 1, data.path("input_tokens").asInt(), data.path("output_tokens").asInt());
        }
        assertThat(output.receive(200, TOPIC)).isNull();
        assertNoCredentials(captured.getAll());
        System.out.println("CODEX tool_result=" + expected + " answer=" + expected);
    }

    @Autowired CliAudit audit;

    @org.springframework.boot.test.context.TestConfiguration(proxyBeanMethods = false)
    static class AuditConfiguration {
        @org.springframework.context.annotation.Bean
        CliAudit cliAudit() { return new CliAudit(); }
    }

    /** 只在 CLI 測試收集協定欄位，不保存請求本文。 */
    static class CliAudit extends org.springframework.web.filter.OncePerRequestFilter {
        record Call(int status, String requestId, boolean stream, boolean store, boolean toolResult) {}
        final List<Call> calls = new java.util.concurrent.CopyOnWriteArrayList<>();

        @Override
        protected void doFilterInternal(jakarta.servlet.http.HttpServletRequest request,
                jakarta.servlet.http.HttpServletResponse response, jakarta.servlet.FilterChain chain)
                throws IOException, jakarta.servlet.ServletException {
            if (!"true".equals(System.getenv("GATE_CODEX_CLI")) || !"/v1/responses".equals(request.getRequestURI())) {
                chain.doFilter(request, response);
                return;
            }
            if (calls.size() >= 2) {
                response.sendError(400);
                return;
            }
            var wrapper = new org.springframework.web.util.ContentCachingRequestWrapper(request, 1024 * 1024);
            chain.doFilter(wrapper, response);
            var body = new ObjectMapper().readTree(wrapper.getContentAsByteArray());
            boolean result = false;
            for (var item : body.path("input")) {
                if ("function_call_output".equals(item.path("type").asString())) result = true;
            }
            var call = new Call(response.getStatus(), response.getHeader("x-request-id"),
                body.path("stream").asBoolean(false), body.path("store").asBoolean(true), result);
            calls.add(call);
            System.out.printf("CODEX POST /v1/responses model_matches=%s stream=%s store=%s tool_result=%s status=%d sse=%s%n",
                "gpt-5.4-mini".equals(body.path("model").asString()), call.stream(), call.store(), result,
                call.status(), String.valueOf(response.getContentType()).startsWith("text/event-stream"));
        }
    }

    private HttpResponse<String> send(String body) throws Exception {
        HttpRequest request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/v1/responses"))
            .timeout(Duration.ofSeconds(90))
            .header("Content-Type", "application/json")
            .header("Authorization", "Bearer " + jwt)
            .POST(HttpRequest.BodyPublishers.ofString(body, UTF_8))
            .build();
        return client.send(request, HttpResponse.BodyHandlers.ofString(UTF_8));
    }

    private void assertUsageEvent(org.springframework.messaging.Message<byte[]> message, JsonNode response,
            HttpResponse<String> gatewayResponse, boolean stream, String status) throws Exception {
        assertThat(message).as("usage event").isNotNull();
        JsonNode data = mapper.readTree(message.getPayload());
        var headers = message.getHeaders();
        assertNoCredentials(headers.toString() + data);
        assertThat(!data.toString().contains(PROMPT)).as("synthetic prompt absent from usage event").isTrue();
        assertThat(!data.toString().contains(ANSWER)).as("synthetic answer absent from usage event").isTrue();
        assertThat(headers.get("ce-type")).isEqualTo("io.github.samzhu.gate.usage");
        assertThat(headers.get("ce-source").toString()).isEqualTo("/gate/usage");
        assertThat(headers.get("ce-id")).isNotNull();
        assertThat(String.valueOf(headers.get("ce-id"))).isNotBlank();
        assertThat(data.path("trace_id").asString()).isEqualTo(String.valueOf(headers.get("ce-id")));
        assertThat(data.path("provider").asString()).isEqualTo("openai");
        assertThat(data.path("status").asString()).isEqualTo(status);
        assertThat(data.path("stream").asBoolean()).isEqualTo(stream);
        assertThat(data.path("response_id").asString()).isEqualTo(response.path("id").asString());
        assertThat(data.path("model").asString()).isEqualTo(response.path("model").asString());
        assertThat(data.path("model").asString()).startsWith("gpt-4.1-mini");
        String requestId = gatewayResponse.headers().firstValue("x-request-id").orElse("");
        assertThat(requestId).as("OpenAI request ID header").isNotBlank();
        assertThat(data.path("request_id").asString()).isNotBlank().isEqualTo(requestId);
        JsonNode usage = response.path("usage");
        JsonNode rawUsage = data.path("raw_usage");
        assertIntegralCount(data, rawUsage, usage, "input_tokens");
        assertIntegralCount(data, rawUsage, usage, "output_tokens");
        if (usage.path("input_tokens_details").path("cached_tokens").isNumber()) {
            JsonNode upstreamCached = usage.path("input_tokens_details").path("cached_tokens");
            JsonNode eventCached = data.path("cache_read_tokens");
            JsonNode rawCached = rawUsage.path("input_tokens_details").path("cached_tokens");
            assertThat(upstreamCached.isIntegralNumber()).isTrue();
            assertThat(eventCached.isIntegralNumber()).isTrue();
            assertThat(eventCached).isEqualTo(upstreamCached);
            assertThat(rawCached).isEqualTo(upstreamCached);
        }
        if (usage.path("output_tokens_details").path("reasoning_tokens").isNumber()) {
            JsonNode upstreamReasoning = usage.path("output_tokens_details").path("reasoning_tokens");
            JsonNode eventReasoning = data.path("reasoning_tokens");
            JsonNode rawReasoning = rawUsage.path("output_tokens_details").path("reasoning_tokens");
            assertThat(upstreamReasoning.isIntegralNumber()).isTrue();
            assertThat(eventReasoning.isIntegralNumber()).isTrue();
            assertThat(eventReasoning).isEqualTo(upstreamReasoning);
            assertThat(rawReasoning).isEqualTo(upstreamReasoning);
        }
    }

    private void assertIntegralCount(JsonNode eventData, JsonNode rawUsage, JsonNode usage, String field) {
        JsonNode upstream = usage.path(field);
        JsonNode event = eventData.path(field);
        JsonNode raw = rawUsage.path(field);
        assertThat(upstream.isIntegralNumber()).as("upstream integral " + field).isTrue();
        assertThat(event.isIntegralNumber()).as("event integral " + field).isTrue();
        assertThat(event).isEqualTo(upstream);
        assertThat(raw).isEqualTo(upstream);
    }

    private void assertNoCredentials(String value) {
        assertThat(!value.contains(apiKey)).as("OpenAI key absent from observed output").isTrue();
        assertThat(!value.contains(jwt)).as("Gate JWT absent from observed output").isTrue();
    }

    private void assertSafeCaptured(CapturedOutput captured) {
        String capturedText = captured.getAll();
        assertNoCredentials(capturedText);
        assertThat(!capturedText.contains(PROMPT)).as("synthetic prompt absent from test output").isTrue();
        assertThat(!capturedText.contains(ANSWER)).as("synthetic answer absent from test output").isTrue();
    }

    private void printSummary(String mode, JsonNode usage, int eventCount) {
        System.out.printf("LIVE27 mode=%s status=success input_tokens=%s output_tokens=%s cached_tokens=%s reasoning_tokens=%s events=%d%n",
            mode, countText(usage.path("input_tokens")), countText(usage.path("output_tokens")),
            countText(usage.path("input_tokens_details").path("cached_tokens")),
            countText(usage.path("output_tokens_details").path("reasoning_tokens")), eventCount);
    }

    private String countText(JsonNode count) {
        return count.isIntegralNumber() ? count.asString() : "unknown";
    }

    private static synchronized String readApiKeyOnce() {
        if (apiKey != null) return apiKey;
        String fifo = System.getenv("GATE_LIVE27_KEY_FIFO");
        if (fifo == null || fifo.isBlank()) throw new IllegalStateException("LIVE27 FIFO is not configured");
        Path path = Path.of(fifo);
        try {
            BasicFileAttributes attributes = Files.readAttributes(path, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
            if (!attributes.isOther() || attributes.isSymbolicLink()) {
                throw new IllegalStateException("LIVE27 key path is not a FIFO");
            }
            Set<PosixFilePermission> permissions = Files.getPosixFilePermissions(path);
            if (!permissions.equals(EnumSet.of(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE))) {
                throw new IllegalStateException("LIVE27 FIFO permissions are not private");
            }
            String supplied = Files.readString(path, UTF_8);
            if (supplied.endsWith("\n")) supplied = supplied.substring(0, supplied.length() - 1);
            if (supplied.endsWith("\r")) supplied = supplied.substring(0, supplied.length() - 1);
            if (supplied.isBlank() || supplied.indexOf('\n') >= 0 || supplied.indexOf('\r') >= 0) {
                throw new IllegalStateException("LIVE27 FIFO must contain one non-empty line");
            }
            apiKey = supplied;
            return apiKey;
        } catch (IOException e) {
            throw new IllegalStateException("LIVE27 key could not be read from FIFO");
        }
    }

    private JsonNode parse(String json) {
        try {
            return mapper.readTree(json);
        } catch (Exception e) {
            throw new AssertionError("OpenAI response JSON could not be parsed");
        }
    }

    private String extractText(JsonNode response) {
        if (response.path("output_text").isString()) return response.path("output_text").asString();
        var result = new StringBuilder();
        for (JsonNode item : response.path("output")) {
            for (JsonNode content : item.path("content")) {
                if (content.path("type").asString().equals("output_text")) result.append(content.path("text").asString());
            }
        }
        return result.toString();
    }

    private List<Frame> parseFrames(String body) {
        var frames = new java.util.ArrayList<Frame>();
        for (String chunk : body.split("\\n\\n")) {
            String event = null;
            StringBuilder data = new StringBuilder();
            for (String line : chunk.split("\\n")) {
                if (line.startsWith("event:")) event = line.substring(6).stripLeading();
                if (line.startsWith("data:")) data.append(line.substring(5).stripLeading());
            }
            if (event != null && !data.isEmpty()) frames.add(new Frame(event, data.toString()));
        }
        return frames;
    }

    private record Frame(String event, String data) {}
}
