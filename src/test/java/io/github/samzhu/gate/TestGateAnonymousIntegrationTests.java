package io.github.samzhu.gate;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.concurrent.atomic.AtomicInteger;

import com.sun.net.httpserver.HttpServer;
import dev.openfeature.sdk.Client;
import dev.openfeature.sdk.ErrorCode;
import dev.openfeature.sdk.FlagEvaluationDetails;
import dev.openfeature.sdk.ProviderState;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.springframework.cloud.stream.binder.test.OutputDestination;
import org.springframework.mock.env.MockEnvironment;
import org.springframework.mock.web.MockHttpServletRequest;
import tools.jackson.databind.ObjectMapper;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class TestGateAnonymousIntegrationTests {

    private static final String MESSAGES = "/v1/messages";
    private static final String COUNT = "/v1/messages/count_tokens";
    private static final String RESPONSES = "/v1/responses";
    private static final String FLAG = "--" + TestGateApplication.FLAG_PROPERTY;
    private static final String USAGE_TOPIC = "llm-gateway-usage";
    private static final HttpClient CLIENT = HttpClient.newHttpClient();
    private static final AtomicInteger UPSTREAM_CALLS = new AtomicInteger();
    private static HttpServer upstream;
    private static TestJwtIssuer issuer;

    @AfterAll
    static void stopUpstream() {
        if (upstream != null) upstream.stop(0);
        CLIENT.close();
    }

    @Test
    void oneTimeOptionControlsOnlyLocalModelPosts() throws Exception {
        startUpstream();
        String upstreamUrl = "http://127.0.0.1:" + upstream.getAddress().getPort();
        String[] common = {
            "--server.port=0",
            "--spring.security.oauth2.resourceserver.jwt.jwk-set-uri=" + upstreamUrl + "/jwks",
            "--spring.security.oauth2.resourceserver.jwt.audiences=" + TestJwtIssuer.CLIENT_ID,
            "--anthropic.api.base-url=" + upstreamUrl,
            "--anthropic.api.keys[0].alias=alpha",
            "--anthropic.api.keys[0].value=test-alpha",
            "--openai.api.api-key=test-openai-secret",
            "--openai.api.base-url=" + upstreamUrl,
            "--management.otlp.metrics.export.enabled=false"
        };

        try (var closed = TestGateApplication.run(common)) {
            int port = port(closed);
            assertThat(send(port, MESSAGES, "{}", null, null).statusCode()).isEqualTo(401);
            assertThat(UPSTREAM_CALLS).hasValue(0);
            assertThat(output(closed).receive(100, USAGE_TOPIC)).isNull();
        }

        try (var directFlagOnly = TestGateApplication.run(append(common, FLAG + "=true"))) {
            int port = port(directFlagOnly);
            assertThat(send(port, MESSAGES, "{}", null, null).statusCode()).isEqualTo(401);
            assertThat(UPSTREAM_CALLS).hasValue(0);
        }

        try (var open = TestGateApplication.run(append(common, "--allow-anonymous=true"))) {
            int port = port(open);
            assertGuardBoundaries(open);
            for (String path : new String[] {MESSAGES, COUNT, RESPONSES}) {
                var response = send(port, path, "{\"metadata\":{\"user_id\":\"forged\"}}", null, null);
                assertThat(response.statusCode()).as(path).isEqualTo(200);
                if (path.equals(MESSAGES) || path.equals(RESPONSES)) {
                    var event = output(open).receive(3000, USAGE_TOPIC);
                    assertThat(event).isNotNull();
                    var data = new ObjectMapper().readTree(event.getPayload());
                    assertThat(data.path("user_id").asString()).isEqualTo("anonymous");
                    assertThat(data.toString()).doesNotContain("forged");
                }
            }
            var validToken = issuer.local(issuer.claims().subject("verified-sub"));
            assertThat(send(port, MESSAGES, "{\"metadata\":{\"user_id\":\"forged\"}}",
                "Bearer " + validToken, null).statusCode()).isEqualTo(200);
            var verifiedEvent = output(open).receive(3000, USAGE_TOPIC);
            assertThat(verifiedEvent).isNotNull();
            var verifiedData = new ObjectMapper().readTree(verifiedEvent.getPayload());
            assertThat(verifiedData.path("user_id").asString()).isEqualTo("verified-sub");
            assertThat(verifiedData.toString()).doesNotContain("forged", "claim-decoy");
            assertThat(output(open).receive(100, USAGE_TOPIC)).isNull();
            assertThat(UPSTREAM_CALLS).hasValue(4);

            String invalid = issuer.invalidSignature();
            assertThat(send(port, MESSAGES, "{}", "Bearer " + invalid, null).statusCode()).isEqualTo(401);
            assertThat(send(port, MESSAGES, "{}", null, "https://example.invalid").statusCode()).isEqualTo(401);
            assertThat(send(port, MESSAGES, "{}", null, null, "GET").statusCode()).isEqualTo(401);
            assertThat(send(port, "/not-a-model-route", "{}", null, null).statusCode()).isEqualTo(401);
            assertThat(UPSTREAM_CALLS).hasValue(4);
            assertThat(output(open).receive(100, USAGE_TOPIC)).isNull();
        }

        try (var explicitFalse = TestGateApplication.run(append(common,
                "--allow-anonymous=true", FLAG + "=false"))) {
            int port = port(explicitFalse);
            assertThat(send(port, MESSAGES, "{}", null, null).statusCode()).isEqualTo(401);
            assertThat(UPSTREAM_CALLS).hasValue(4);
        }
    }

    @Test
    void guardRejectsNonReadyErrorAndThrownEvaluations() {
        var environment = mockEnvironment("127.0.0.1", "test");
        var launch = new TestGateApplication.TestAuthBypassLaunch(true);
        var details = new FlagEvaluationDetails<Boolean>("test-auth-bypass", true, null, "STATIC", null, null, null);
        var notReady = mock(Client.class);
        when(notReady.getBooleanDetails("test-auth-bypass", false)).thenReturn(details);
        when(notReady.getProviderState()).thenReturn(ProviderState.NOT_READY);
        assertThat(new TestAuthBypassConfiguration.TestAuthBypassGuard(notReady, environment, launch).isEnabled()).isFalse();

        var error = mock(Client.class);
        var erroredDetails = new FlagEvaluationDetails<Boolean>("test-auth-bypass", true, null, "ERROR",
            ErrorCode.GENERAL, "evaluation failed", null);
        when(error.getBooleanDetails("test-auth-bypass", false)).thenReturn(erroredDetails);
        when(error.getProviderState()).thenReturn(ProviderState.READY);
        assertThat(new TestAuthBypassConfiguration.TestAuthBypassGuard(error, environment, launch).isEnabled()).isFalse();

        var throwing = mock(Client.class);
        when(throwing.getBooleanDetails("test-auth-bypass", false)).thenThrow(new IllegalStateException("test"));
        assertThat(new TestAuthBypassConfiguration.TestAuthBypassGuard(throwing, environment, launch).isEnabled()).isFalse();
    }

    @Test
    void parserRequiresOneExactOption() {
        assertThat(TestGateApplication.parse("--allow-anonymous=true").enabled()).isTrue();
        assertThat(TestGateApplication.parse().enabled()).isFalse();
        assertThat(TestGateApplication.parse("--allow-anonymous=false").enabled()).isFalse();
        assertThat(TestGateApplication.parse("--allow-anonymous=true", "--allow-anonymous=false").enabled()).isFalse();
        assertThat(TestGateApplication.parse("--allow-anonymous=true", "--allow-anonymous=true").enabled()).isFalse();
        assertThat(TestGateApplication.parse("--allow-anonymous=True").enabled()).isFalse();
    }


    private static void assertGuardBoundaries(org.springframework.context.ConfigurableApplicationContext context) {
        var client = context.getBean(dev.openfeature.sdk.Client.class);
        var launch = new TestGateApplication.TestAuthBypassLaunch(true);
        var environment = mockEnvironment("127.0.0.1", "test");
        var guard = new TestAuthBypassConfiguration.TestAuthBypassGuard(client, environment, launch);
        var request = new MockHttpServletRequest("POST", MESSAGES);
        request.setRemoteAddr("127.0.0.1");
        request.addHeader("Host", "127.0.0.1:8080");
        assertThat(guard.matches(request)).isTrue();

        request.addHeader("Origin", "https://example.invalid");
        assertThat(guard.matches(request)).isFalse();
        request.removeHeader("Origin");
        request.addHeader("X-Forwarded-For", "127.0.0.1");
        assertThat(guard.matches(request)).isFalse();
        request.removeHeader("X-Forwarded-For");
        request.removeHeader("Host");
        request.addHeader("Host", "attacker.invalid");
        assertThat(guard.matches(request)).isFalse();
        request.removeHeader("Host");
        request.addHeader("Host", "127.0.0.1:8080");
        request.setRemoteAddr("192.0.2.10");
        assertThat(guard.matches(request)).isFalse();

        var mixedProfiles = mockEnvironment("127.0.0.1", "test", "prod");
        assertThat(new TestAuthBypassConfiguration.TestAuthBypassGuard(client, mixedProfiles, launch).isEnabled()).isFalse();
        var noProfile = mockEnvironment("127.0.0.1");
        assertThat(new TestAuthBypassConfiguration.TestAuthBypassGuard(client, noProfile, launch).isEnabled()).isFalse();
        var publicBinding = mockEnvironment("0.0.0.0", "test");
        assertThat(new TestAuthBypassConfiguration.TestAuthBypassGuard(client, publicBinding, launch).isEnabled()).isFalse();
    }

    private static MockEnvironment mockEnvironment(String binding, String... profiles) {
        var environment = new MockEnvironment();
        environment.setActiveProfiles(profiles);
        environment.setProperty("server.address", binding);
        return environment;
    }

    private static void startUpstream() throws Exception {
        issuer = new TestJwtIssuer(CLIENT);
        String jwks = issuer.publicKeys();
        upstream = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        upstream.createContext("/jwks", exchange -> respond(exchange, 200, "application/json", jwks));
        upstream.createContext("/", exchange -> {
            UPSTREAM_CALLS.incrementAndGet();
            String body = exchange.getRequestURI().getPath().equals(COUNT)
                ? "{\"input_tokens\":7}"
                : exchange.getRequestURI().getPath().equals(RESPONSES)
                    ? "{\"id\":\"resp_test\",\"usage\":{\"input_tokens\":2,\"output_tokens\":1}}"
                    : "{\"id\":\"msg_test\",\"model\":\"test\",\"stop_reason\":\"end_turn\",\"usage\":{\"input_tokens\":2,\"output_tokens\":1}}";
            exchange.getResponseHeaders().set("request-id", "req-anonymous-test");
            exchange.getResponseHeaders().set("x-request-id", "req-anonymous-test");
            respond(exchange, 200, "application/json", body);
        });
        upstream.start();
    }

    private static void respond(com.sun.net.httpserver.HttpExchange exchange, int status, String contentType, String body)
            throws IOException {
        try (exchange) {
            byte[] bytes = body.getBytes(UTF_8);
            exchange.getResponseHeaders().set("Content-Type", contentType);
            exchange.sendResponseHeaders(status, bytes.length);
            exchange.getResponseBody().write(bytes);
        }
    }

    private static HttpResponse<String> send(int port, String path, String body, String authorization, String origin)
            throws Exception {
        return send(port, path, body, authorization, origin, "POST");
    }

    private static HttpResponse<String> send(int port, String path, String body, String authorization, String origin,
            String method) throws Exception {
        var builder = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
            .timeout(Duration.ofSeconds(10)).header("Content-Type", "application/json");
        if (authorization != null) builder.header("Authorization", authorization);
        if (origin != null) builder.header("Origin", origin);
        builder.method(method, method.equals("GET") ? HttpRequest.BodyPublishers.noBody()
            : HttpRequest.BodyPublishers.ofString(body));
        return CLIENT.send(builder.build(), HttpResponse.BodyHandlers.ofString(UTF_8));
    }

    private static String[] append(String[] values, String... additions) {
        String[] result = java.util.Arrays.copyOf(values, values.length + additions.length);
        System.arraycopy(additions, 0, result, values.length, additions.length);
        return result;
    }

    private static int port(org.springframework.context.ConfigurableApplicationContext context) {
        return context.getEnvironment().getProperty("local.server.port", Integer.class);
    }

    private static OutputDestination output(org.springframework.context.ConfigurableApplicationContext context) {
        return context.getBean(OutputDestination.class);
    }

}
