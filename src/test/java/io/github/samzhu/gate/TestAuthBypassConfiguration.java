package io.github.samzhu.gate;

import java.util.Set;

import dev.openfeature.sdk.Client;
import dev.openfeature.sdk.ProviderState;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.ApplicationRunner;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.core.env.Environment;
import org.springframework.http.HttpMethod;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.util.matcher.RequestMatcher;

@TestConfiguration(proxyBeanMethods = false)
class TestAuthBypassConfiguration {

    @Bean
    TestAuthBypassGuard testAuthBypassGuard(Client client, Environment environment,
            org.springframework.beans.factory.ObjectProvider<TestGateApplication.TestAuthBypassLaunch> launch) {
        return new TestAuthBypassGuard(client, environment, launch.getIfAvailable(() -> new TestGateApplication.TestAuthBypassLaunch(false)));
    }

    @Bean
    @Order(Ordered.HIGHEST_PRECEDENCE)
    SecurityFilterChain testAnonymousModelRequests(HttpSecurity http, TestAuthBypassGuard guard) throws Exception {
        http.securityMatcher((RequestMatcher) guard::matches)
            .csrf(csrf -> csrf.disable())
            .sessionManagement(session -> session.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
            .authorizeHttpRequests(auth -> auth.anyRequest().permitAll());
        return http.build();
    }

    @Bean
    ApplicationRunner logTestAuthBypassStatus(TestAuthBypassGuard guard) {
        Logger log = LoggerFactory.getLogger(TestGateApplication.class);
        return args -> {
            if (guard.isEnabled()) {
                log.warn("本機測試允許匿名請求。匿名模型 POST 僅限 127.0.0.1；移除 --allow-anonymous=true 並重啟即可復原。");
            } else {
                log.info("本機測試未允許匿名請求。模型 POST 仍需有效 Bearer Access Token。");
            }
        };
    }

    /** 檢查 OpenFeature 決策與 HTTP 本機邊界，決定是否選用匿名安全鏈。 */
    static final class TestAuthBypassGuard implements RequestMatcher {

        private static final String FLAG_KEY = "test-auth-bypass";
        private static final Set<String> MODEL_POSTS = Set.of(
            "/v1/messages", "/v1/messages/count_tokens", "/v1/responses");
        private static final Set<String> ALLOWED_PROFILES = Set.of("local", "dev", "test");

        private final Client client;
        private final Environment environment;
        private final TestGateApplication.TestAuthBypassLaunch launch;

        TestAuthBypassGuard(Client client, Environment environment, TestGateApplication.TestAuthBypassLaunch launch) {
            this.client = client;
            this.environment = environment;
            this.launch = launch;
        }

        /** 只有明確啟動、白名單環境、loopback 綁定及 READY 的 true 評估才開啟。 */
        boolean isEnabled() {
            if (!launch.enabled() || !loopbackBinding() || !allowedProfiles()) return false;
            try {
                var details = client.getBooleanDetails(FLAG_KEY, false);
                return client.getProviderState() == ProviderState.READY
                    && details.getErrorCode() == null
                    && Boolean.TRUE.equals(details.getValue());
            } catch (RuntimeException exception) {
                return false;
            }
        }

        /** 只接受沒有 Authorization、Origin 或代理標頭的本機模型 POST。 */
        @Override
        public boolean matches(jakarta.servlet.http.HttpServletRequest request) {
            if (!isEnabled() || !request.getMethod().equals(HttpMethod.POST.name())
                    || !MODEL_POSTS.contains(request.getRequestURI())) return false;
            if (request.getHeader("Authorization") != null || request.getHeader("Origin") != null) return false;
            if (hasForwardedHeader(request) || !validHost(request.getHeader("Host"))) return false;
            return isLoopback(request.getRemoteAddr());
        }

        private boolean loopbackBinding() {
            return "127.0.0.1".equals(environment.getProperty("server.address"));
        }

        private boolean allowedProfiles() {
            String[] activeProfiles = environment.getActiveProfiles();
            if (activeProfiles.length == 0) return false;
            Set<String> active = Set.of(activeProfiles);
            return active.stream().allMatch(ALLOWED_PROFILES::contains);
        }

        private static boolean hasForwardedHeader(jakarta.servlet.http.HttpServletRequest request) {
            return request.getHeader("Forwarded") != null
                || request.getHeader("X-Forwarded-For") != null
                || request.getHeader("X-Forwarded-Host") != null
                || request.getHeader("X-Forwarded-Port") != null
                || request.getHeader("X-Forwarded-Prefix") != null
                || request.getHeader("X-Forwarded-Proto") != null;
        }

        private static boolean validHost(String host) {
            if (host == null) return false;
            return host.equals("localhost") || host.equals("127.0.0.1")
                || host.matches("localhost:[0-9]{1,5}") || host.matches("127\\.0\\.0\\.1:[0-9]{1,5}");
        }

        private static boolean isLoopback(String address) {
            return "127.0.0.1".equals(address);
        }
    }

}
