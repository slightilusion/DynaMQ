# DynaMQ

<p align="center">
  <strong>🚀 High-Performance Enterprise MQTT Broker for Million-Scale IoT Devices</strong>
</p>

<p align="center">
  <a href="https://github.com/slightilusion/DynaMQ/blob/master/LICENSE">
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

- **High-Concurrency Reactive Core** — Built on Eclipse Vert.x 4 non-blocking I/O with full MQTT QoS 0 / 1 / 2 support, persistent sessions, and offline message queuing.
- **Enterprise Cluster Resilience** — Hazelcast 5 clustering with configurable TCP/IP or Kubernetes discovery, split-brain quorum, automatic stale-connection cleanup on node failure, and **cluster-wide LWT (Last Will & Testament) failover delivery**.
- **Backpressure & Bounded Memory Protection** — Outbound write-queue high-water marks, slow-consumer disconnect thresholds, per-client inflight/queue/subscription caps, and LRU + byte-budget + TTL **bounded retain caches**.
- **Shared Subscriptions** — Full `$share/{group}/{filter}` round-robin load-balanced delivery across subscriber groups.
- **Distributed State & Kafka Integration** — Redis-backed sessions, subscriptions, retained messages, users, ACLs, and audit logs; idempotent Kafka producer (`acks=all`) and hardened `KafkaCommandConsumer` with lifecycle management (`dynamq.kafka.consumer.enabled`).
- **Fail-Closed Security & Admin RBAC** — BCrypt-only MQTT authentication, fail-closed ACL enforcement, TLS/mTLS/WSS transport, Admin API RBAC (`ADMIN` vs `VIEWER` scoped API keys, backward-compatible `ADMIN_API_KEY`), and bounded operation audit logging.
- **Modern Vue 3 Admin Console** — Web console for Dashboard, Clients, Cluster, ACL Rules, Data Routes, Kafka Config, Monitoring, **Retained Messages (`/retained`)**, **MQTT Users (`/users`)**, and **Operation Audit Logs (`/audit`)**.
- **Observability & Benchmark Suite** — Prometheus `/metrics`, `/health`, and `/ready` probes plus a self-contained MQTT benchmark CLI & JUnit 5 verification suite (`docs/BENCHMARK.md`).

## 🏗️ Architecture

```
                   ┌──────────────────────┐
                   │   Admin Console      │
                   │  (Vue 3 + Nginx)     │
                   └──────────┬───────────┘
                              │
                   ┌──────────▼───────────┐
                   │   Nginx Load Balancer│
                   │  :1880 (MQTT) / :8000│
                   └──────────┬───────────┘
                              │
          ┌───────────────────┼───────────────────┐
          │                   │                   │
    ┌───────────┐       ┌───────────┐       ┌───────────┐
    │ DynaMQ-1  │◄─────►│ DynaMQ-2  │◄─────►│ DynaMQ-3  │
    │ (Vert.x)  │  HZ   │ (Vert.x)  │  HZ   │ (Vert.x)  │
    └─────┬─────┘       └─────┬─────┘       └─────┬─────┘
          │    Failover & LWT │ Cluster Bus       │
          └───────────────────┼───────────────────┘
                              │
                       ┌──────▼──────┐
                       │    Redis    │
                       │ (Sessions,  │
                       │  Subs, ACL, │
                       │  Retained,  │
                       │  Users,     │
                       │  Audit)     │
                       └──────┬──────┘
                              │
                       ┌──────▼──────┐
                       │    Kafka    │
                       │ (Data Routes│
                       │  & Command  │
                       │  Consumer)  │
                       └─────────────┘
```

## 🚀 Quick Start

### Prerequisites

- Java 17+ and Maven 3.9+
- Docker & Docker Compose v2 (for cluster deployment)
- Node.js 22+ (optional, for local Admin UI development)

### Build & Verify

```bash
git clone https://github.com/slightilusion/DynaMQ.git
cd DynaMQ
mvn -B clean verify
```

### Run Standalone

DynaMQ starts fail-closed by default and requires an `ADMIN_API_KEY`:

```bash
export ADMIN_API_KEY="$(openssl rand -hex 32)"
java -jar target/DynaMQ-1.0-SNAPSHOT.jar
```

### Run Cluster (Docker Compose)

```bash
cd deploy
cp .env.example .env
# Edit .env and set a strong ADMIN_API_KEY (and Redis/Kafka endpoints if external)
docker compose up -d --build
```

See [deploy/README.md](deploy/README.md) for production deployment, TLS configuration, and the security checklist.

## 📡 Ports & Probes

| Service | Port | Endpoint / Protocol | Description |
|---------|------|---------------------|-------------|
| MQTT (TCP) | `1883` | MQTT 3.1.1 | Plaintext MQTT (disable in prod via `plaintext-enabled: false`) |
| MQTT over TLS | `8883` | MQTTS | TLS 1.2 / 1.3 (optional mTLS) |
| MQTT over WebSocket | `8083` / `8084` | `/mqtt` (WS / WSS) | Optional WebSocket / secure WebSocket MQTT |
| Admin API | `8080` | `/health`, `/api/admin/*` | REST API protected by `X-API-Key` RBAC |
| Admin UI | `3000` (`8080` internal) | HTTP | Vue 3 Web Console (non-root Nginx) |
| Metrics & Probes | `9090` | `/metrics`, `/health`, `/ready` | Prometheus scrape, liveness, and readiness probes |

## ⚙️ Configuration Highlights

DynaMQ uses nested `dynamq.*` kebab-case YAML configuration in `src/main/resources/application.yml` (see `deploy/application.prod.yml` for a TLS-enforced production template):

- **Backpressure & Bounded Caches**: `dynamq.mqtt.outbound-write-queue-high-water-mark`, `backpressure-disconnect-threshold`, `max-inflight-messages`, `max-queued-messages`, `max-subscriptions-per-client`, `retain-max-entries`, `retain-max-payload-bytes`, `retain-ttl-seconds`, `session-expiry`.
- **Admin RBAC & Audit**: `dynamq.admin.auth.api-key` (`ADMIN_API_KEY`), `dynamq.admin.auth.keys` (`ADMIN` / `VIEWER` scoped keys), `dynamq.admin.audit.max-entries`.
- **Kafka Producer & Command Consumer**: `dynamq.kafka.producer.acks` (`"all"`), `enable-idempotence`, `dynamq.kafka.consumer.enabled`, `group-id`, `auto-offset-reset`.
- **Cluster Discovery & Split-Brain**: `DYNAMQ_HAZELCAST_MEMBERS`, `DYNAMQ_HAZELCAST_KUBERNETES_ENABLED`, `DYNAMQ_HAZELCAST_SPLIT_BRAIN_ENABLED`, `DYNAMQ_HAZELCAST_QUORUM_SIZE`, `DYNAMQ_HAZELCAST_SSL_ENABLED`.

Runtime environment overrides supported by `AppConfig`: `NODE_NAME`, `HOSTNAME`, `MQTT_PORT`, `ADMIN_PORT`, `REDIS_URL`, `REDIS_HOST`, `REDIS_PORT`, `KAFKA_BOOTSTRAP_SERVERS`, `ADMIN_API_KEY` (minimum 32 characters when admin auth is enabled), `ADMIN_CORS_ALLOWED_ORIGINS`, `ADMIN_CORS_ORIGINS`, `MQTT_AUTH_PROVIDER`, `MQTT_ACL_PROVIDER`, `MQTT_AUTH_USERNAME`, `MQTT_AUTH_PASSWORD_HASH`, `MQTT_AUTH_USERS`, `SSL_CERT_PATH`, `SSL_KEY_PATH`, `SSL_KEY_PASSWORD`, `SSL_KEYSTORE_PATH`, `SSL_TRUSTSTORE_PATH`, and `SSL_CA_CERT_PATH`.

## 🖥️ Admin Console Pages

| Route | Page | Description |
|-------|------|-------------|
| `/` | Dashboard | Real-time cluster KPIs and connection summary |
| `/clients` | Clients | Active/offline sessions, subscriptions, and force-kick |
| `/cluster` | Cluster | Node heartbeats, online status, and JVM memory |
| `/acl` | ACL Rules | Topic publish/subscribe ACL rule management |
| `/routes` | Data Routes | MQTT-to-Kafka routing rules and payload transforms |
| `/kafka` | Kafka Config | Kafka bridge configuration and live broker connectivity |
| `/monitoring` | Monitoring | Real-time throughput, QoS breakdown, and JVM charts |
| `/retained` | Retained Messages | Paginated retained message explorer & cluster-wide deletion |
| `/users` | MQTT Users | Paginated MQTT user management (BCrypt-hashed, never exposes secrets) |
| `/audit` | Audit Logs | Paginated Admin API operation audit trail (`SUCCESS` / `DENIED` / `FAILURE`) |

## 📊 Monitoring

Prometheus metrics are exposed at `http://localhost:9090/metrics` (with liveness at `:9090/health` and dependency-aware readiness at `:9090/ready`).

Key metrics:
- `dynamq_connections_active`, `dynamq_connections_total`, `dynamq_connections_rejected_total`
- `dynamq_messages_received_total`, `dynamq_messages_sent_total`, `dynamq_messages_qos0_total`, `dynamq_messages_qos1_total`, `dynamq_messages_qos2_total`
- `dynamq_messages_dropped_total`, `dynamq_connections_backpressure_disconnects_total`
- `dynamq_retain_evictions_total`, `dynamq_subscriptions_count`, `dynamq_subscriptions_rejected_total`
- `dynamq_cluster_failover_connections_cleaned_total`, `dynamq_cluster_failover_lwt_published_total`
- `dynamq_kafka_publish_success_total`, `dynamq_kafka_publish_failed_total`, `dynamq_kafka_commands_received_total`, `dynamq_kafka_commands_failed_total`
- `dynamq_mqtt_publish_latency_seconds`, `dynamq_kafka_publish_latency_seconds`
- `jvm_*` (heap, GC, threads, CPU)

## 🧪 Load Testing & Benchmarks

Run the fast CI benchmark verification suite:

```bash
mvn -B test -Dtest=BenchmarkStatsTest,MqttBenchmarkSuiteTest
```

Or run opt-in high-concurrency standalone / cluster benchmarks:

```bash
./tools/run_benchmark.sh --host 127.0.0.1 --port 1883 --scenario all --clients 100 --messages 100
```

See [docs/BENCHMARK.md](docs/BENCHMARK.md) for full CLI usage, multi-node cluster runs, and metric interpretation.

## 🛠️ Tech Stack

| Component | Technology |
|-----------|------------|
| Core | Java 17, Eclipse Vert.x 4.5.11 |
| Clustering | Hazelcast 5.3.6 |
| State Store | Redis |
| Messaging | Apache Kafka |
| Metrics | Micrometer + Prometheus |
| Admin UI | Vue 3, Vite, Element Plus |

## 📖 Documentation

- [Deployment & Production Hardening Guide](deploy/README.md)
- [Admin REST API & RBAC Documentation](docs/API.md)
- [Load Testing & Benchmark Guide](docs/BENCHMARK.md)

## 📄 License

This project is licensed under the Apache License 2.0 - see the [LICENSE](LICENSE) file for details.

## 👤 Maintainer

**XioPhan**
- Email: slightilusion@gmail.com
- GitHub: [@slightilusion](https://github.com/slightilusion)
