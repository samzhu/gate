package io.github.samzhu.gate;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.testcontainers.Testcontainers;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.Network;
import org.testcontainers.containers.wait.strategy.Wait;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.assertj.core.api.Assertions.assertThat;

/** 從已建置的 Gate 映像驗證 SSE 時序。透過 -PgateImage 指定要啟動的本機映像。 */
@Tag("gateway-image")
class GatewayImageTests {

    @Test
    @Timeout(180)
    void forwardsFirstEventBeforeUpstreamFinishes() throws Exception {
        var upstream = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        var proceed = new CountDownLatch(1);
        try (var client = HttpClient.newHttpClient();
             var network = Network.newNetwork();
             var rabbit = new GenericContainer<>("rabbitmq:4-management-alpine");
             var gate = new GenericContainer<>(System.getProperty("gate.test.image"))) {
            var issuer = new TestJwtIssuer(client);
            byte[] keys = issuer.publicKeys().getBytes(UTF_8);
            upstream.createContext("/jwks", exchange -> {
                try (exchange) {
                    exchange.getResponseHeaders().set("Content-Type", "application/json");
                    exchange.sendResponseHeaders(200, keys.length);
                    exchange.getResponseBody().write(keys);
                }
            });
            upstream.createContext("/v1/messages", exchange -> {
                try (exchange) {
                    exchange.getRequestBody().readAllBytes();
                    exchange.getResponseHeaders().set("Content-Type", "text/event-stream");
                    exchange.sendResponseHeaders(200, 0);
                    var stream = exchange.getResponseBody();
                    stream.write("event: message_start\ndata:{\"type\":\"message_start\"}\n\n".getBytes(UTF_8));
                    stream.flush();
                    // 只有用戶端已收到第一筆才送出第二筆，避免緩衝到結尾仍誤判通過。
                    if (proceed.await(6, TimeUnit.SECONDS)) {
                        stream.write("event: message_stop\ndata: {\"type\":\"message_stop\"}\n\n".getBytes(UTF_8));
                    }
                } catch (InterruptedException ex) {
                    Thread.currentThread().interrupt();
                }
            });
            upstream.start();
            int port = upstream.getAddress().getPort();
            Testcontainers.exposeHostPorts(port);
            String base = "http://host.testcontainers.internal:" + port;
            rabbit.withNetwork(network).withNetworkAliases("mq").withExposedPorts(5672).start();
            gate.withNetwork(network).withExposedPorts(8080)
                .withEnv("SPRING_PROFILES_ACTIVE", "local")
                .withEnv("RABBITMQ_HOST", "mq")
                .withEnv("GATE_OAUTH_CLIENT_ID", TestJwtIssuer.CLIENT_ID)
                .withEnv("ANTHROPIC_API_KEYS_0_ALIAS", "local")
                .withEnv("ANTHROPIC_API_KEYS_0_VALUE", "test-local")
                .withEnv("ANTHROPIC_API_BASEURL", base)
                .withEnv("SPRING_SECURITY_OAUTH2_RESOURCESERVER_JWT_JWKSETURI", base + "/jwks")
                .waitingFor(Wait.forHttp("/v1/messages").forStatusCode(401)).start();

            var uri = URI.create("http://" + gate.getHost() + ":" + gate.getMappedPort(8080) + "/v1/messages");
            var idClaims = issuer.claims().subject("image-user").claim("nonce", "fixture").build();
            var rejected = HttpRequest.newBuilder(uri).timeout(Duration.ofSeconds(10))
                .header("Authorization", "Bearer " + issuer.local(idClaims.toJSONObject(), null))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString("{}")).build();
            assertThat(client.send(rejected, HttpResponse.BodyHandlers.discarding()).statusCode()).isEqualTo(401);

            var request = HttpRequest.newBuilder(uri).version(HttpClient.Version.HTTP_1_1)
                .timeout(Duration.ofSeconds(15))
                .header("Authorization", "Bearer " + issuer.local(issuer.claims().subject("image-user")))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString("{\"stream\":true}")).build();
            var response = client.send(request, HttpResponse.BodyHandlers.ofInputStream());
            try (var reader = new BufferedReader(new InputStreamReader(response.body(), UTF_8))) {
                assertThat(response.statusCode()).isEqualTo(200);
                assertThat(reader.readLine()).isEqualTo("event:message_start");
                assertThat(reader.readLine()).isEqualTo("data: {\"type\":\"message_start\"}");
                assertThat(reader.readLine()).isEmpty();
                proceed.countDown();
                assertThat(reader.readLine()).isEqualTo("event:message_stop");
                assertThat(reader.readLine()).isEqualTo("data: {\"type\":\"message_stop\"}");
                assertThat(reader.readLine()).isEmpty();
                assertThat(reader.readLine()).isNull();
            }
        } finally {
            proceed.countDown();
            upstream.stop(0);
        }
    }
}
