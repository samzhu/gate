# Gate - Enterprise LLM API Gateway

Gate proxies Anthropic Messages for Claude Code and OpenAI Responses for Codex. See [OpenAI request, response, and token examples](docs/CODEX-GATEWAY.md#openai-input-output) for JSON, streaming, and tool calls.

## Overview

**Gate** connects your clients to Anthropic and OpenAI, offering:

- **Unified Access Control**: OAuth2 authentication with JWKS validation
- **Token Usage Tracking**: Capture input/output tokens for every API call, published via CloudEvents to message queues
- **API Key Rotation**: Multiple Anthropic API keys with Round Robin load distribution
- **Full Observability**: OpenTelemetry integration for distributed tracing and metrics
- **Resilience**: Circuit breaker pattern to prevent cascade failures
- **Streaming Support**: Full SSE streaming support for Claude API responses

## Tech Stack

| Component | Technology |
|-----------|------------|
| Framework | [Spring Boot 4.2.1](docs/UPGRADE_TO_SPRING_BOOT_4.md) |
| Build | Gradle Wrapper 9.9.4 |
| Cloud | Spring Cloud 2026.0.1 / Spring Cloud GCP 9.0.0 |
| Gateway | Spring Cloud Gateway Server Web MVC |
| Language | Java 25 |
| Runtime | GraalVM Native Image |
| Security | OAuth2 Resource Server (JWKS) |
| Messaging | Spring Cloud Stream (RabbitMQ / GCP Pub/Sub) |
| Resilience | Resilience4j Circuit Breaker |
| Observability | OpenTelemetry, Micrometer |
| Event Format | CloudEvents v1.0 |

## Architecture

```
┌─────────────┐     ┌─────────────────────────────────┐     ┌─────────────────┐
│ Claude Code │     │           Gate                  │     │  Anthropic API  │
│    CLI      │────▶│  ┌──────────────────────────┐   │────▶│                 │
│             │     │  │ 1. OAuth2 JWT Validation │   │     │ api.anthropic.  │
└─────────────┘     │  │ 2. API Key Injection     │   │     │     com         │
                    │  │ 3. Proxy Request         │   │     └─────────────────┘
                    │  │ 4. Extract Token Usage   │   │
                    │  │ 5. Publish Usage Event   │   │
                    │  └──────────────────────────┘   │
                    └───────────────┬─────────────────┘
                                    │
                                    ▼
                    ┌───────────────────────────────────┐
                    │     Message Queue                 │
                    │  (RabbitMQ / GCP Pub/Sub)         │
                    │                                   │
                    │   Topic: llm-gateway-usage        │
                    │   Format: CloudEvents v1.0        │
                    └───────────────────────────────────┘
```

## Features

### API Proxy

- **Endpoint**: `POST /v1/messages`
- **Streaming**: Full SSE streaming support (~99% of Claude Code traffic)
- **Non-streaming**: JSON response support
- **Transparent proxy**: Maintains Anthropic API compatibility

### Authentication

- Send a signed JWT **access token** as `Authorization: Bearer <access_token>`. Gate rejects ID tokens and opaque refresh tokens with HTTP 401 before proxying.
- Gate requires `exp` and a JOSE `typ` of `at+jwt` or `application/at+jwt`. The [gate-cli](https://github.com/samzhu/gate-cli) client already uses `access_token`. Check the issuer’s token format before upgrading. Tokens without this marker are rejected. See [OmniHubs compatibility](docs/FEATURE-USAGE-TRACKING.md#omnihubs-權杖相容性).
- Gate copies the verified JWT `sub` into the `ce-subject` header and `user_id` payload field. See [identity tests and local OAuth2 setup](docs/FEATURE-USAGE-TRACKING.md#jwt-身分與用量歸屬).
- Set `GATE_OAUTH_CLIENT_ID` to the same OAuth client ID used by `gate-cli`. Gate requires that exact ID in `aud`. Missing configuration returns 401 on protected requests. Gate does not need a client secret.
- Gate verifies the signature and timestamps. Set `spring.security.oauth2.resourceserver.jwt.issuer-uri` to restrict the issuer. The current policy does not require a specific scope or nonblank subject.

### API Key Management

- Multiple Anthropic API keys support
- Round Robin rotation strategy
- Key alias for tracking without exposing actual keys
- Thread-safe key selection with AtomicInteger

### Usage Tracking

Captures token usage from every request and publishes CloudEvents:

```json
{
  "specversion": "1.0",
  "id": "4c71578c899ae6249e5b70d07900fc93",
  "type": "io.github.samzhu.gate.usage",
  "source": "/gate/usage",
  "subject": "user-uuid-12345",
  "time": "2025-11-26T10:30:00.000Z",
  "datacontenttype": "application/json",
  "data": {
    "user_id": "user-uuid-12345",
    "event_time": "2025-11-26T10:30:00.000Z",
    "model": "claude-sonnet-4-5-20250929",
    "provider": "anthropic",
    "response_id": "msg_016pGU1jGmczbq7p4JTfAqmn",
    "request_id": "req_018EeWyXxfu5pfWkrYcMdjWG",
    "input_tokens": 30,
    "output_tokens": 148,
    "cache_creation_tokens": 0,
    "cache_read_tokens": 0,
    "raw_usage": {"input_tokens": 30, "output_tokens": 148, "cache_creation_input_tokens": 0, "cache_read_input_tokens": 0},
    "latency_ms": 7257,
    "stream": true,
    "stop_reason": "end_turn",
    "status": "success",
    "key_alias": "primary",
    "trace_id": "4c71578c899ae6249e5b70d07900fc93",
    "stop_reason": "end_turn"
  }
}
```

### Observability

| Signal | Local Development | GCP Production |
|--------|-------------------|----------------|
| Traces | Tempo | Cloud Trace |
| Metrics | Prometheus | Cloud Monitoring |
| Logs | Loki | Cloud Logging |

Automatic Docker Compose integration detects `grafana/otel-lgtm` and configures OTLP exporters.

### Circuit Breaker

- Failure rate threshold: 50%
- Slow call threshold: 100% (>30s)
- Open state duration: 60s
- Half-open permitted calls: 10

## Quick Start

### Prerequisites

- Java 25
- Docker & Docker Compose
- Anthropic API Key(s)
- OAuth2 Authorization Server with JWKS endpoint

### Local Development

From the repository root, copy the local settings template if you have not already created the file.

```bash
cp -n config/application-secrets.properties.example config/application-secrets.properties
```

Set the JWKS URL, the OAuth client ID shared with `gate-cli`, and the Anthropic API keys in `config/application-secrets.properties`. Keep this file out of version control. Start Docker, then run Gate.

```bash
./gradlew bootRun
```

With the default `local,dev` profiles, Spring Boot uses [compose.yaml](compose.yaml) to start RabbitMQ and Grafana LGTM. Gate listens on [localhost:8080](http://localhost:8080). Open [Grafana](http://localhost:3000) or [RabbitMQ Management](http://localhost:15672) to inspect local services.

`bootRun`, a packaged JAR, and a container image always require a valid Bearer access token for model requests. To test the forwarding flow without a token, start the test application with this one-time option:

```bash
./gradlew bootTestRun --args='--allow-anonymous=true'
```

The test application binds to `127.0.0.1`. The option applies only to that process and only to `POST /v1/messages`, `POST /v1/messages/count_tokens`, and `POST /v1/responses`. Startup logs show whether the bypass is enabled. When enabled, the warning says that anonymous model requests are limited to loopback. Stop the process and restart without the option to restore JWT checks. Running `./gradlew bootTestRun` without the option keeps the bypass off. Starting the process sends no model request. A local program can use the open endpoints during the whole process lifetime. If you configure a real API key and real upstream URL, a request can incur charges.

Run the HTTP integration suites with a local JWKS server, mock upstream, and test message binder:

```bash
./gradlew test --tests '*GatewayIntegrationTests' --tests '*TestGateAnonymousIntegrationTests'
```

The test application uses the Spring Cloud Stream test binder by default. Its random-port integration test verifies that successful mock-upstream requests publish usage events without a broker.

To verify the security decision without sending a model request, inspect the startup log. With the option, it says `本機測試允許匿名請求`; without the option, it says `本機測試未允許匿名請求`. If you need an HTTP check, first ensure no real upstream key is configured, then send a request that stops at Gate's missing-key check:

```bash
curl -i -X POST http://127.0.0.1:8080/v1/messages \
  -H 'Content-Type: application/json' \
  -d '{}'
```

With the option enabled and no Anthropic key configured, Gate returns HTTP 500 with `No Anthropic API key configured`. Without the option, Gate returns HTTP 401 before the handler. This check is safe only while no real upstream key is configured. With a real key and URL, a successful anonymous request can reach the upstream and incur charges. The option remains active until you stop the test process.

See [local service lifecycle](docs/DEVELOPMENT-NOTES.md#81-本地開發-checklist) for sharing services between runs. The [optional test issuer](docs/FEATURE-USAGE-TRACKING.md#重跑方式) runs separately. Its generic JWT is only useful for rejection tests.

### Configure Claude Code CLI

After login, `gate-cli` updates the Claude Code settings below. Claude Code adds the Bearer prefix when it sends a request to Gate. Gate uses its own API key for the upstream request.

```json
{
  "env": {
    "ANTHROPIC_BASE_URL": "https://your-gate-instance.com",
    "ANTHROPIC_AUTH_TOKEN": "your-access-token"
  }
}
```

## Configuration

### Profile Architecture

Gate uses a multi-dimensional profile design:

```
gate/
├── src/main/resources/           # Packaged in Docker Image
│   ├── application.yaml          # Base shared configuration
│   ├── application-local.yaml    # Infrastructure: Local (RabbitMQ)
│   └── application-gcp.yaml      # Infrastructure: GCP (Pub/Sub)
│
└── config/                       # External config (K8s ConfigMap)
    ├── application-lab.yaml      # Environment: LAB
    ├── application-sit.yaml      # Environment: SIT
    ├── application-uat.yaml      # Environment: UAT
    ├── application-prod.yaml     # Environment: PROD
    └── application-secrets.properties  # Local secrets (gitignore)
```

**Activation Examples**:
```bash
# Local development (default)
SPRING_PROFILES_ACTIVE=local,dev

# Local + LAB environment values
SPRING_PROFILES_ACTIVE=local,lab

# GCP + PROD environment
SPRING_PROFILES_ACTIVE=gcp,prod
```

### Key Configuration Properties

**application.yaml**:
```yaml
spring:
  security:
    oauth2:
      resourceserver:
        jwt:
          jwk-set-uri: https://your-auth-server/.well-known/jwks.json
          audiences: ${GATE_OAUTH_CLIENT_ID:}

anthropic:
  api:
    base-url: https://api.anthropic.com
    keys:
      - alias: "primary"
        value: ${ANTHROPIC_KEY_PRIMARY:}
      - alias: "secondary"
        value: ${ANTHROPIC_KEY_SECONDARY:}

openai:
  api:
    api-key: ${OPENAI_API_KEY:}
    key-alias: ${OPENAI_KEY_ALIAS:openai-primary}
    base-url: https://api.openai.com
```

### Environment Variables

| Variable | Description | Convention |
|----------|-------------|------------|
| `spring.profiles.active` | Active profiles | Spring property |
| `spring.security.oauth2.resourceserver.jwt.jwk-set-uri` | JWKS endpoint | Spring property |
| `anthropic.api.keys[0].value` | API key value | Spring property |
| `openai.api.api-key` | OpenAI Responses server-side API key. A non-empty value enables `POST /v1/responses`. | Spring property |
| `openai.api.key-alias` | Alias written to usage events | Spring property |
| `openai.api.base-url` | Fixed OpenAI upstream origin. Clients cannot override it. | Spring property |
| `OTEL_EXPORTER_OTLP_ENDPOINT` | OTLP endpoint | OTel standard |

## API Reference

### Messages API

**Endpoint**: `POST /v1/messages`

**Headers**:
| Header | Required | Description |
|--------|----------|-------------|
| `Authorization` | Yes | Bearer JWT access token |
| `Content-Type` | Yes | `application/json` |

**Request Body**: Same as [Anthropic Messages API](https://platform.claude.com/docs/en/api/messages/create)

**Response**: Proxied from Anthropic API (streaming or non-streaming)

### Health Check

**Endpoint**: `GET /actuator/health`

**Response**:
```json
{
  "status": "UP",
  "components": {
    "circuitBreaker": {"status": "UP", "details": {"state": "CLOSED"}},
    "pubsub": {"status": "UP"},
    "apiKeys": {"status": "UP", "details": {"count": 2}}
  }
}
```

### Error Responses

If Spring Security rejects a bearer token, the client receives HTTP 401 with a `WWW-Authenticate: Bearer` challenge. Gate sends no upstream request and publishes no usage event. Do not rely on a JSON body for this response.

Errors handled inside the application can use the Anthropic JSON format.

```json
{
  "type": "error",
  "error": {
    "type": "authentication_error",
    "message": "Invalid or expired access token"
  }
}
```

| Error Type | HTTP Status | Description |
|------------|-------------|-------------|
| `authentication_error` | 401 | Invalid/expired JWT |
| `overloaded_error` | 503 | Circuit breaker open |
| `api_error` | 502 | Upstream error |

## Deployment

### Docker

```dockerfile
FROM eclipse-temurin:25-jre-alpine
COPY build/libs/gate.jar /app/
EXPOSE 8080
ENTRYPOINT ["java", "-jar", "/app/gate.jar"]
```

### GraalVM Native

```bash
./gradlew nativeCompile
# Output: build/native/nativeCompile/gate
```

Benefits:
- Startup time < 100ms
- 70% reduced memory footprint
- Ideal for Kubernetes/Cloud Run

### Kubernetes

```yaml
apiVersion: apps/v1
kind: Deployment
metadata:
  name: gate
spec:
  replicas: 3
  template:
    spec:
      containers:
      - name: gate
        image: gate:latest
        ports:
        - containerPort: 8080
        resources:
          requests:
            memory: "256Mi"
            cpu: "200m"
          limits:
            memory: "512Mi"
            cpu: "1000m"
        livenessProbe:
          httpGet:
            path: /actuator/health/liveness
            port: 8080
        readinessProbe:
          httpGet:
            path: /actuator/health/readiness
            port: 8080
        env:
        - name: spring.profiles.active
          value: "gcp,prod"
        - name: GATE_OAUTH_CLIENT_ID
          value: "your-gate-cli-client-id"
        - name: spring.security.oauth2.resourceserver.jwt.jwk-set-uri
          value: "https://your-auth-server/oauth2/jwks"
        - name: anthropic.api.keys[0].alias
          value: "primary"
        - name: anthropic.api.keys[0].value
          valueFrom:
            secretKeyRef:
              name: anthropic-secrets
              key: api-key-primary
```

### Cloud Run with OTel Sidecar

```yaml
apiVersion: serving.knative.dev/v1
kind: Service
metadata:
  name: gate
spec:
  template:
    metadata:
      annotations:
        run.googleapis.com/container-dependencies: "{app:[collector]}"
    spec:
      containers:
        - name: app
          image: gate:latest
          env:
            - name: OTEL_EXPORTER_OTLP_ENDPOINT
              value: "http://localhost:4318"
        - name: collector
          image: us-docker.pkg.dev/cloud-ops-agents-artifacts/cloud-run-otel-collector/otel-collector:latest
```

## Observability

### Local Development

Start Gate with [the local development instructions](#local-development), then open [Grafana](http://localhost:3000).

**Query Examples**:

- **Traces (Tempo)**: `{resource.service.name="gate"}`
- **Logs (Loki)**: `{service_name="gate"} | json | trace_id != ""`
- **Metrics (Prometheus)**: `rate(http_server_requests_seconds_count{application="gate"}[5m])`

### Trace ID Design

| ID Type | Format | Source | Purpose |
|---------|--------|--------|---------|
| `traceId` | 32 hex chars | OpenTelemetry | End-to-end request tracing |
| `messageId` | `msg_xxx` | Anthropic response body | Message identification |
| `anthropicRequestId` | `req_xxx` | Anthropic response header | Report issues to Anthropic |

### Troubleshooting Guide

| Issue Type | Use Field | Where to Query |
|------------|-----------|----------------|
| Gateway internal | `trace_id` | Cloud Trace, application logs |
| Anthropic API issue | `request_id` | Contact Anthropic support |
| User-specific issue | `trace_id` + `subject` | Usage event data (BigQuery) |

## Development

### Build

```bash
# Compile
./gradlew compileJava

# Build JAR
./gradlew build

# Build native image
./gradlew nativeCompile

# Run tests
./gradlew test
```

### Gateway acceptance tests

Run `./gradlew test --tests '*GatewayIntegrationTests' --tests '*TestGateAnonymousIntegrationTests'` to exercise the HTTP routes on random ports with local JWKS, a simulated upstream and the Spring Cloud Stream test binder. No Anthropic credentials, cloud account or running broker are required. See the [forwarding and retry cases](docs/UPGRADE_TO_SPRING_BOOT_4.md) for the expected responses.

After building `gate:local`, run `./gradlew test -PgateImage=gate:local --tests '*GatewayImageTests'` to check [first-event delivery in the container](docs/UPGRADE_TO_SPRING_BOOT_4.md#原生映像的-sse-驗收). This check requires Docker.

### Project Structure

```
src/main/java/io/github/samzhu/gate/
├── GateApplication.java
├── config/
│   ├── AnthropicProperties.java
│   ├── GatewayConfig.java
│   ├── SecurityConfig.java
│   └── Resilience4jConfig.java
├── filter/
│   ├── ApiKeyInjectionFilter.java
│   └── RequestLoggingFilter.java
├── handler/
│   ├── StreamingProxyHandler.java
│   └── NonStreamingProxyHandler.java
├── service/
│   ├── ApiKeyRotationService.java
│   └── UsageEventPublisher.java
├── model/
│   ├── UsageEventData.java
│   └── StreamEvent.java
├── util/
│   ├── SseParser.java
│   └── TokenExtractor.java
└── exception/
    └── GlobalExceptionHandler.java
```

## Performance

| Metric | Target |
|--------|--------|
| Proxy latency overhead | < 50ms |
| Throughput | 1000 RPS |
| Streaming first byte | < 100ms |
| Memory footprint | < 512MB |

## Security Considerations

- API keys stored in Kubernetes Secrets or Cloud Secret Manager
- Keys injected via environment variables, never in config files
- API keys automatically redacted in logs
- Request/response content not logged (only metadata)
- GDPR compliant - minimal data collection

## Related Projects

- **Gate-CLI**: Client CLI tool for OAuth2 login and Claude Code configuration (separate project)

## References

- [Spring Cloud Gateway Server Web MVC](https://docs.spring.io/spring-cloud-gateway/reference/spring-cloud-gateway-server-webmvc/starter.html)
- [Spring Cloud GCP Pub/Sub](https://googlecloudplatform.github.io/spring-cloud-gcp/9.0.0/reference/html/index.html#spring-cloud-stream)
- [CloudEvents Specification](https://cloudevents.io/)
- [Anthropic Messages API](https://platform.claude.com/docs/en/api/messages/create)
- [Anthropic Streaming](https://platform.claude.com/docs/en/build-with-claude/streaming)
- [Claude Code Configuration](https://code.claude.com/docs/en/network-config)

## License

[Add your license here]

## Contributing

[Add contribution guidelines here]
