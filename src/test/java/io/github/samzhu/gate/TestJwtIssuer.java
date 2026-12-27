package io.github.samzhu.gate;

import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Date;
import java.util.Map;

import com.nimbusds.jose.JOSEObjectType;
import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.JWSHeader;
import com.nimbusds.jose.JWSObject;
import com.nimbusds.jose.Payload;
import com.nimbusds.jose.crypto.RSASSASigner;
import com.nimbusds.jose.jwk.JWK;
import com.nimbusds.jose.jwk.JWKSet;
import com.nimbusds.jose.jwk.RSAKey;
import com.nimbusds.jose.jwk.gen.RSAKeyGenerator;
import com.nimbusds.jwt.JWTClaimsSet;
import tools.jackson.databind.ObjectMapper;

import static java.nio.charset.StandardCharsets.UTF_8;

/**
 * 測試專用的 JWT 簽發器。預設在記憶體內簽發，啟用本機 OAuth2 服務時，
 * 另將該服務的公開金鑰加入測試 JWKS。正式應用程式不會信任這些金鑰。
 */
final class TestJwtIssuer {

    static final String CLIENT_ID = "gate-cli-test";
    private static final String MOCK_URL = "http://127.0.0.1:8090/gate";
    private final boolean useMockAuth = Boolean.getBoolean("gate.test.mockAuth");
    private final HttpClient client;
    private final RSAKey key;

    TestJwtIssuer(HttpClient client) throws Exception {
        this.client = client;
        this.key = new RSAKeyGenerator(2048).keyID("test").generate();
    }

    String publicKeys() throws Exception {
        var keys = new ArrayList<JWK>();
        keys.add(key.toPublicJWK());
        if (useMockAuth) {
            var response = request(HttpRequest.newBuilder(URI.create(MOCK_URL + "/jwks")).GET());
            keys.addAll(JWKSet.parse(response).toPublicJWKSet().getKeys());
        }
        return new JWKSet(keys).toString();
    }

    /** 模擬服務發出 typ=JWT 的權杖，即使簽章受信任也應被拒絕。 */
    String mockToken(String subject, ObjectMapper mapper) throws Exception {
        String form = "grant_type=client_credentials&client_id=gate&client_secret=local&subject="
            + URLEncoder.encode(subject, UTF_8);
        var response = request(HttpRequest.newBuilder(URI.create(MOCK_URL + "/token"))
            .header("Content-Type", "application/x-www-form-urlencoded")
            .POST(HttpRequest.BodyPublishers.ofString(form)));
        return mapper.readTree(response).required("access_token").asString();
    }

    private String request(HttpRequest.Builder request) throws Exception {
        var response = client.send(request.timeout(Duration.ofSeconds(5)).build(), HttpResponse.BodyHandlers.ofString());
        if (response.statusCode() != 200) {
            throw new IllegalStateException("本機 OAuth2 測試服務回傳 HTTP " + response.statusCode());
        }
        return response.body();
    }

    JWTClaimsSet.Builder claims() {
        return new JWTClaimsSet.Builder().audience(CLIENT_ID)
            .expirationTime(Date.from(Instant.now().plusSeconds(3600)))
            .claim("user_id", "claim-decoy").claim("email", "fixture@example.invalid");
    }

    String local(JWTClaimsSet.Builder claims) throws Exception {
        // 保留明確傳入的 null，避免與省略 sub 的案例變成相同的 JWT。
        return local(claims.build().toJSONObject(true), "at+jwt");
    }

    String local(Map<String, Object> fields, String type) throws Exception {
        return sign(key, fields, type);
    }

    String invalidSignature() throws Exception {
        // 保留相同的 kid，確保驗證失敗來自簽章不符。
        RSAKey otherKey = new RSAKeyGenerator(2048).keyID(key.getKeyID()).generate();
        return sign(otherKey, claims().subject("test-user").build().toJSONObject(), "at+jwt");
    }

    private String sign(RSAKey signingKey, Map<String, Object> fields, String type) throws Exception {
        var header = new JWSHeader.Builder(JWSAlgorithm.RS256).keyID(signingKey.getKeyID());
        if (type != null) {
            header.type(new JOSEObjectType(type));
        }
        var jwt = new JWSObject(header.build(), new Payload(fields));
        jwt.sign(new RSASSASigner(signingKey));
        return jwt.serialize();
    }
}
