package io.github.samzhu.gate.config;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.task.TaskDecorator;
import org.springframework.core.task.support.ContextPropagatingTaskDecorator;

/**
 * 可觀測性配置
 *
 * <p>配置 Tracing Context 傳播，確保追蹤資訊在非同步任務間的完整性。
 *
 * <p>Spring Boot 3.2+ 行為：
 * <ul>
 *   <li>任何 {@link TaskDecorator} bean 會自動套用到 auto-configured executor</li>
 *   <li>Virtual Threads 啟用時，executor 是 {@code SimpleAsyncTaskExecutor}</li>
 *   <li>{@code @Observed} 註解支援由 {@code management.observations.annotations.enabled=true} 啟用</li>
 * </ul>
 *
 * @see <a href="https://docs.spring.io/spring-boot/reference/actuator/tracing.html">Spring Boot Tracing</a>
 * @see <a href="https://github.com/spring-projects/spring-boot/wiki/Spring-Boot-3.2-Release-Notes">Spring Boot 3.2 Release Notes</a>
 */
@Configuration
public class ObservabilityConfig {

    /** 建立非同步追蹤設定，工作裝飾器由 Spring 管理。 */
    public ObservabilityConfig() {}

    /**
     * 保留非同步工作的追蹤資訊。
     *
     * <p>Spring Boot 會將此裝飾器套用到自動設定的工作執行器，
     * 讓虛擬執行緒可以沿用呼叫端的追蹤資訊。
     *
     * @return ContextPropagatingTaskDecorator 實例
     */
    @Bean
    public TaskDecorator contextPropagatingTaskDecorator() {
        return new ContextPropagatingTaskDecorator();
    }
}
