# DynaMQ

<p align="center">
  <strong>🚀 High-Performance MQTT Broker for Million-Scale IoT Devices</strong>
</p>

<p align="center">
  <a href="https://github.com/slightilusion/DynaMQ/blob/main/LICENSE">
    <img src="https://img.shields.io/badge/License-Apache%202.0-blue.svg" alt="License">
  </a>
  <a href="https://github.com/slightilusion/DynaMQ">
    <img src="https://img.shields.io/badge/Java-17+-orange.svg" alt="Java Version">
  </a>
  <a href="https://vertx.io/">
    <img src="https://img.shields.io/badge/Vert.x-4.5.11-purple.svg" alt="Vert.x Version">
  </a>
</p>

---

## ✨ Features

- **High Performance** - Built on Eclipse Vert.x reactive toolkit for non-blocking I/O
- **Horizontal Scaling** - Hazelcast-based clustering supports millions of concurrent connections
- **Distributed State** - Redis-backed session and subscription management
- **Kafka Integration** - Seamless message bridging to Apache Kafka
- **Prometheus Metrics** - Built-in metrics endpoint for monitoring
- **Modern Admin UI** - Vue.js-based web console for cluster management

## 🏗️ Architecture

```
                   ┌─────────────────┐
                   │   Admin UI      │
                   │   (Vue.js)      │
                   └────────┬────────┘
                            │
          ┌─────────────────┼─────────────────┐
          │                 │                 │
    ┌───────────┐    ┌───────────┐    ┌───────────┐
    │ DynaMQ-1  │    │ DynaMQ-2  │    │ DynaMQ-3  │
    │  (Node)   │◄──►│  (Node)   │◄──►│  (Node)   │
    └─────┬─────┘    └─────┬─────┘    └─────┬─────┘
          │      Hazelcast │ Cluster        │
          └─────────────────┼─────────────────┘
                            │
                     ┌──────▼──────┐
                     │    Redis    │
                     │ (State Store)│
                     └──────┬──────┘
                            │
                     ┌──────▼──────┐
                     │    Kafka    │
                     │ (Optional)  │
                     └─────────────┘
```

## 🚀 Quick Start

### Prerequisites

- Java 17+
- Maven 3.6+
- Docker & Docker Compose (for cluster deployment)

### Build & Verify

```bash
git clone https://github.com/slightilusion/DynaMQ.git
cd DynaMQ
mvn clean verify
```

### Run Standalone

```bash
java -jar target/DynaMQ-1.0-SNAPSHOT.jar
```

### Run Cluster (Docker Compose)

```bash
cd deploy
docker compose up -d --build
```

## 📡 Ports

| Service | Port | Description |
|---------|------|-------------|
| MQTT | 1883 | MQTT Protocol |
| MQTT over TLS | 8883 | Optional SSL/TLS MQTT |
| MQTT over WebSocket | 8083 | Optional WebSocket MQTT (`/mqtt`) |
| Admin API | 8080 | REST API (`/health`, `/api/admin/*`) |
| Admin UI | 3000 | Web Console |
| Metrics | 9090/metrics | Prometheus Endpoint |

## ⚙️ Configuration

DynaMQ uses nested `dynamq.*` kebab-case YAML configuration in `src/main/resources/application.yml`. Key settings:

```yaml
dynamq:
  server:
    port: 1883
    ssl-port: 8883
    websocket-port: 8083
    max-connections: 150000
    verticle-instances: 8

  mqtt:
    max-message-size: 65536
    default-qos: 1
    keep-alive-max: 300
    session-expiry: 86400

  cluster:
    enabled: true
    type: hazelcast
    node-name: ${HOSTNAME:node-1}

  admin:
    port: 8080
    auth:
      enabled: true
      api-key: ${ADMIN_API_KEY:}

  redis:
    enabled: true
    connection-string: redis://localhost:6379
    max-pool-size: 512
    max-waiting-handlers: 2048

  kafka:
    enabled: true
    bootstrap-servers: localhost:9092
    topic-prefix: dynamq.

  metrics:
    enabled: true
    port: 9090
    path: /metrics
```

Runtime environment overrides supported by `AppConfig`: `NODE_NAME`, `HOSTNAME`, `MQTT_PORT`, `ADMIN_PORT`, `REDIS_HOST`, `REDIS_PORT`, `ADMIN_API_KEY` (minimum 32 characters when admin auth is enabled), `ADMIN_CORS_ALLOWED_ORIGINS`, `ADMIN_CORS_ORIGINS`, `SSL_CERT_PATH`, `SSL_KEY_PATH`, and `SSL_KEY_PASSWORD`.

## 📊 Monitoring

Access Prometheus metrics at `http://localhost:9090/metrics` (health checks also available at `http://localhost:9090/health` and `http://localhost:9090/ready`).

Key metrics:
- `dynamq_connections_active` - Current active MQTT connections (gauge)
- `dynamq_connections_total` - Total MQTT connections (counter)
- `dynamq_connections_rejected_total` - Total rejected MQTT connections (counter)
- `dynamq_messages_received_total` - Total messages received (counter)
- `dynamq_messages_sent_total` - Total messages delivered to subscribers (counter)
- `dynamq_subscriptions_count` - Current active subscriptions (gauge)
- `dynamq_mqtt_publish_latency_seconds` - MQTT publish routing latency histogram (timer)
- `dynamq_kafka_publish_latency_seconds` - Kafka publish latency histogram (timer)
- `jvm_*` - JVM memory, GC, thread, classloader, and CPU metrics

## 🛠️ Tech Stack

| Component | Technology |
|-----------|------------|
| Core | Java 17, Vert.x 4.5.11 |
| Clustering | Hazelcast 5.3.6 |
| State Store | Redis |
| Messaging | Apache Kafka |
| Metrics | Micrometer + Prometheus |
| Admin UI | Vue.js 3, Element Plus |

## 📖 Documentation

- [Deployment Guide](deploy/README.md)
- [API Documentation](docs/API.md)

## 📄 License

This project is licensed under the Apache License 2.0 - see the [LICENSE](LICENSE) file for details.

## 👤 Maintainer

**XioPhan**
- Email: slightilusion@gmail.com
- GitHub: [@slightilusion](https://github.com/slightilusion)

---

<p align="center">
  Made with ❤️ for the IoT community
</p>
