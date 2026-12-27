package io.github.samzhu.gate;

import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.cloud.stream.binder.test.EnableTestBinder;
import org.springframework.context.annotation.Bean;
// import org.testcontainers.grafana.LgtmStackContainer;
import org.testcontainers.utility.DockerImageName;

@TestConfiguration(proxyBeanMethods = false)
@EnableTestBinder
class TestcontainersConfiguration {

	// @Bean
	// @ServiceConnection
	// LgtmStackContainer grafanaLgtmContainer() {
	// 	return new LgtmStackContainer(DockerImageName.parse("grafana/otel-lgtm:latest"));
	// }

}
