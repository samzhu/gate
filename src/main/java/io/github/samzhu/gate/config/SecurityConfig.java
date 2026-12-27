package io.github.samzhu.gate.config;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.security.oauth2.server.resource.autoconfigure.JwkSetUriJwtDecoderBuilderCustomizer;
import org.springframework.boot.security.oauth2.server.resource.autoconfigure.OAuth2ResourceServerProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configuration.EnableWebSecurity;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.oauth2.core.OAuth2Error;
import org.springframework.security.oauth2.core.OAuth2TokenValidator;
import org.springframework.security.oauth2.core.OAuth2TokenValidatorResult;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.jwt.JwtTypeValidator;
import org.springframework.security.web.SecurityFilterChain;

import static org.springframework.security.config.Customizer.withDefaults;

/**
 * Spring Security 安全配置
 *
 * <p>配置 OAuth2 Resource Server 使用 JWT 驗證，實現 API 閘道的認證機制：
 * <ul>
 *   <li>JWT 驗證透過 JWKS（JSON Web Key Set）端點取得公鑰</li>
 *   <li>無狀態 Session（適合 API Gateway）</li>
 *   <li>停用 CSRF（RESTful API 不需要）</li>
 * </ul>
 *
 * <p>端點權限：
 * <ul>
 *   <li>{@code /actuator/**} - 公開存取（健康檢查、指標）</li>
 *   <li>{@code /api/event_logging/batch} - 公開存取（Anthropic 1P 遙測 stub）</li>
 *   <li>其他端點 - 只接受有效的 JWT Access Token</li>
 * </ul>
 *
 * <p>JWKS 配置位於 {@code application.yaml}：
 * <pre>{@code
 * spring.security.oauth2.resourceserver.jwt.jwk-set-uri=https://your-auth-server/.well-known/jwks.json
 * }</pre>
 *
 * @see io.github.samzhu.gate.exception.GlobalExceptionHandler
 */
@Configuration
@EnableWebSecurity
public class SecurityConfig {

    /** 建立安全設定，驗證鏈由 {@link #securityFilterChain} 組裝。 */
    public SecurityConfig() {}

    private static final Logger log = LoggerFactory.getLogger(SecurityConfig.class);

    /** Nimbus 預設不接受 at+jwt，改由下方的 Spring Security 驗證器統一檢查用途。 */
    @Bean
    JwkSetUriJwtDecoderBuilderCustomizer accessTokenDecoder() {
        return builder -> builder.validateType(false);
    }

    /** 只接受明確標示用途的 JWT Access Token，拒絕缺少 typ 或僅標示 JWT 的權杖。 */
    @Bean
    JwtTypeValidator accessTokenTypes() {
        var validator = new JwtTypeValidator("at+jwt", "application/at+jwt");
        validator.setAllowEmpty(false);
        return validator;
    }

    /** Boot 核對 aud。未指定唯一的共用 client ID 時，仍允許啟動與健康檢查，但拒絕代理請求。 */
    @Bean
    OAuth2TokenValidator<Jwt> accessTokenClaims(OAuth2ResourceServerProperties properties) {
        var audiences = properties.getJwt().getAudiences();
        boolean configured = audiences != null && audiences.size() == 1 && !audiences.getFirst().isBlank();
        if (!configured) {
            log.warn("未設定唯一的 Gate OAuth client ID，代理請求將回傳 401");
        }
        var invalid = OAuth2TokenValidatorResult.failure(
            new OAuth2Error("invalid_token", "A valid access token is required", null));
        return jwt -> {
            if (!configured || jwt.getExpiresAt() == null
                    || (jwt.hasClaim("token_use") && !"access".equals(jwt.getClaims().get("token_use")))) {
                return invalid;
            }
            return OAuth2TokenValidatorResult.success();
        };
    }

    /**
     * 保護代理路由，僅開放 Actuator 與用戶端遙測端點。
     *
     * @param http Spring Security 提供的安全設定
     * @return 不建立工作階段的 JWT 驗證鏈
     * @throws Exception 安全設定無法建立時
     */
    @Bean
    public SecurityFilterChain securityFilterChain(HttpSecurity http) throws Exception {
        log.info("設定 OAuth2 資源伺服器的 JWT 驗證");
        http
            // 停用 CSRF (API Gateway 不需要)
            .csrf(csrf -> csrf.disable())
            // 無狀態 Session
            .sessionManagement(session ->
                session.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
            // 端點權限配置
            .authorizeHttpRequests(auth -> auth
                // Actuator 端點公開
                .requestMatchers("/actuator/**").permitAll()
                // Anthropic 1P 遙測 stub 公開（Claude Code 自動發送）
                .requestMatchers("/api/event_logging/batch").permitAll()
                // 其他所有請求需要認證
                .anyRequest().authenticated()
            )
            // OAuth2 Resource Server - JWT 驗證
            .oauth2ResourceServer(oauth2 -> oauth2
                .jwt(withDefaults())
            );

        return http.build();
    }
}
