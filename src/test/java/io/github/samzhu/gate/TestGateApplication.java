package io.github.samzhu.gate;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.ConfigurableApplicationContext;

public class TestGateApplication {

    static final String FLAG_PROPERTY = "arconia.openfeature.flags.test-auth-bypass.enabled";
    static final String LAUNCH_BEAN = "testAuthBypassLaunch";

    public static void main(String[] args) {
        run(args);
    }

    /** 以 test-only 安全鏈啟動 Gate，並把匿名選項限制在本次程序。 */
    static ConfigurableApplicationContext run(String... args) {
        var launch = parse(args);
        var builder = new SpringApplicationBuilder(GateApplication.class)
            .sources(TestcontainersConfiguration.class, TestAuthBypassConfiguration.class)
            .properties(Map.of(
                "spring.profiles.active", "test",
                "spring.docker.compose.enabled", "false",
                "server.address", "127.0.0.1",
                "spring.cloud.stream.default-binder", "test",
                "management.otlp.metrics.export.enabled", "false",
                "spring.cloud.gcp.core.enabled", "false",
                "spring.cloud.gcp.pubsub.enabled", "false",
                "spring.cloud.gcp.secretmanager.enabled", "false"))
            .initializers(context -> context.getBeanFactory().registerSingleton(
                LAUNCH_BEAN, new TestAuthBypassLaunch(launch.enabled())));
        if (launch.enabled()) builder.properties(Map.of(FLAG_PROPERTY, "true"));
        return builder.run(launch.applicationArguments().toArray(String[]::new));
    }

    /** 只接受恰好出現一次的完整匿名選項，並從 Spring 屬性中移除該選項。 */
    static LaunchArguments parse(String... args) {
        int optionCount = 0;
        boolean exactTrue = false;
        List<String> applicationArguments = new ArrayList<>();
        for (String arg : args) {
            if (arg.startsWith("--allow-anonymous")) {
                optionCount++;
                exactTrue = arg.equals("--allow-anonymous=true");
                continue;
            }
            applicationArguments.add(arg);
        }
        boolean enabled = optionCount == 1 && exactTrue;
        return new LaunchArguments(enabled, List.copyOf(applicationArguments));
    }

    record LaunchArguments(boolean enabled, List<String> applicationArguments) {}
    record TestAuthBypassLaunch(boolean enabled) {}

}
