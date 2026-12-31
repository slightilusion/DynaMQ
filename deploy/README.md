# DynaMQ Cluster Deployment & Production Hardening Guide

## Quick Start

### Prerequisites
- Docker & Docker Compose v2
- Java 17+ and Maven 3.9+ (optional, for local verification outside Docker)
- Node.js 22+ (optional, for local Admin UI development)

### 1. Configure Environment Secrets

DynaMQ enforces fail-closed security defaults (`dynamq.admin.auth.enabled=true`, `dynamq.auth.enabled=true`, `dynamq.acl.enabled=true`). All Docker Compose templates require `ADMIN_API_KEY` to be explicitly configured (no hardcoded default secrets):

```bash
cd deploy
cp .env.example .env
# Edit .env and set a strong ADMIN_API_KEY (e.g., `openssl rand -hex 32`)
# plus REDIS_URL and KAFKA_BOOTSTRAP_SERVERS for your environment.
```

### 2. Local / Self-Built 3-Node Cluster

Both `deploy/Dockerfile` and `deploy/Dockerfile.admin-ui` use multi-stage builds and run as dedicated non-root users (`dynamq` UID `1001` and `nginxinc/nginx-unprivileged` UID `101`), so no pre-built host artifacts in `target/` are required:

```bash
cd deploy
docker compose up -d --build
docker compose ps
```

### 3. Production Deployment (GHCR Pre-Published Images)

For production deployments using `ghcr.io/slightilusion/dynamq` and `ghcr.io/slightilusion/dynamq-admin-ui`:

```bash
cd deploy
# Ensure ADMIN_API_KEY, REDIS_URL, and KAFKA_BOOTSTRAP_SERVERS are set in .env or environment
docker compose -f docker-compose.prod.yml up -d
```

For strict TLS-only production deployments, mount `deploy/application.prod.yml` to `/app/application.yml:ro` and your TLS certificates to `/app/certs:ro` on each broker service. `deploy/application.prod.yml` disables plaintext MQTT (`plaintext-enabled: false`), enforces TLS 1.2/1.3 (`ssl.enabled: true`), enables Redis-backed auth/ACL, configures scoped `ADMIN` + `VIEWER` RBAC keys, and bounds retain caches, outbound queues, and audit logs.

### 4. Multi-Host Cluster (`server-a` & `server-b`)

Use `deploy/docker-compose-server-a.yml` (Nodes 1 & 2) and `deploy/docker-compose-server-b.yml` (Node 3 + Admin UI) with `DYNAMQ_HAZELCAST_MEMBERS` set to the routable IPs/hostnames of all broker nodes and a shared `REDIS_URL`.

---

## Kubernetes HA Deployment (Helm v3)

A production-ready Helm v3 chart is provided in `deploy/helm/dynamq/`. It deploys:
- A 3-replica broker `StatefulSet` running as non-root UID `1001` with pod anti-affinity, `/health` liveness and `/ready` readiness probes on port `9090`, and `DYNAMQ_HAZELCAST_KUBERNETES_ENABLED=true`.
- A headless `Service` (`<release>-headless`, port `5701`) and least-privilege `ServiceAccount` + `Role`/`RoleBinding` for Hazelcast Kubernetes peer discovery.
- A `PodDisruptionBudget` (`minAvailable: 2` by default) matching `DYNAMQ_HAZELCAST_QUORUM_SIZE=2` so node drains never break cluster quorum.
- A client `Service` (MQTT/MQTTS, Admin API, Prometheus metrics) and a non-root Admin UI `Deployment` + `Service`.

External managed or operator-deployed Redis and Kafka clusters are required (they are intentionally **not** bundled in this chart).

### 1. Create Required Kubernetes Secrets

Never hardcode `ADMIN_API_KEY`, Redis credentials, or TLS private keys in Helm values files:

```bash
kubectl create namespace dynamq

# Admin API key (minimum 32 characters; optional VIEWER key for values-prod.yaml)
kubectl create secret generic dynamq-admin-secret \
  --namespace dynamq \
  --from-literal=ADMIN_API_KEY="$(openssl rand -hex 32)" \
  --from-literal=ADMIN_VIEWER_API_KEY="$(openssl rand -hex 32)"

# External Redis connection string (used by values-prod.yaml)
kubectl create secret generic dynamq-redis-secret \
  --namespace dynamq \
  --from-literal=REDIS_URL="redis://:strongpassword@redis.messaging.svc.cluster.local:6379"

# TLS certificate & private key for MQTTS (port 8883)
kubectl create secret tls dynamq-tls \
  --namespace dynamq \
  --cert=server.crt \
  --key=server.key
```

### 2. Install or Upgrade the Chart

For default development/staging HA installs:

```bash
helm upgrade --install dynamq deploy/helm/dynamq \
  --namespace dynamq \
  --set redis.url="redis://redis.messaging.svc.cluster.local:6379" \
  --set kafka.bootstrapServers="kafka.messaging.svc.cluster.local:9092"
```

For fail-closed TLS-only production installs (mirrors `deploy/application.prod.yml` with plaintext MQTT disabled, Redis auth/ACL enabled, hard pod anti-affinity, and Secret-backed credentials):

```bash
helm upgrade --install dynamq deploy/helm/dynamq \
  --namespace dynamq \
  -f deploy/helm/dynamq/values-prod.yaml \
  --set kafka.bootstrapServers="kafka-bootstrap.messaging.svc.cluster.local:9092"
```

### 3. Validate Rendered Manifests Locally

```bash
helm lint deploy/helm/dynamq
helm lint deploy/helm/dynamq -f deploy/helm/dynamq/values-prod.yaml
helm template dynamq deploy/helm/dynamq | kubeconform -strict -summary
helm template dynamq deploy/helm/dynamq -f deploy/helm/dynamq/values-prod.yaml | kubeconform -strict -summary
```

---

## Local Testcontainers Integration Testing

Unit tests (`*Test.java`) use in-memory test doubles and require **no Docker daemon**:

```bash
mvn -B test
```

Real-backend integration tests (`*IT.java`) run via `maven-failsafe-plugin` against live Redis and Kafka Testcontainers (Docker required):
- `RedisLuaScriptsIT`: executes all 6 production Redis Lua scripts (`RedisOfflineMessageStore`, `RedisSessionManager`, `NodeHealthMonitor`) against `redis:7-alpine`.
- `KafkaIntegrationIT`: verifies `KafkaPublisher` (`acks=all`, idempotence) and `KafkaCommandConsumer` (delivery, consumer group rebalancing, offset commits) against `apache/kafka-native:3.8.0`.
- `HazelcastFailoverIT`: starts two clustered Vert.x/Hazelcast nodes backed by `redis:7-alpine`, terminates one node, and verifies stale connection cleanup and LWT delivery.

Run the full build (unit tests + integration tests + JaCoCo + SpotBugs) or only the integration suite:

```bash
# Full verification (unit + integration tests + JaCoCo + SpotBugs)
mvn -B verify

# Integration tests only
mvn -B test-compile failsafe:integration-test failsafe:verify
```

---

## Ports & Health Probes

| Service | Host Port | Container Port | Probe / Description |
|---------|-----------|----------------|---------------------|
| MQTT (LB) | `1880` | `1883` | Load-balanced MQTT (`docker-compose.yml` / `prod.yml`) |
| MQTTS (TLS) | `8883` | `8883` | TLS 1.2/1.3 MQTT (recommended for production) |
| MQTT WebSocket | `8083` / `8084` | `8083` / `8084` | Optional WS / WSS (`/mqtt`) |
| Admin API (LB) | `8000` | `8080` | Load-balanced Admin REST API + `GET /health` |
| Admin UI | `3000` | `8080` | Non-root Nginx Vue 3 Web Console |
| Metrics & Probes (per node) | `9090` | `9090` | `GET /metrics` (Prometheus), `GET /health` (liveness), `GET /ready` (readiness) |
| Multi-host Nodes (A/B) | `1883-1885`, `8080-8082`, `9090-9092` | `1883`, `8080`, `9090` | Direct node ports in `docker-compose-server-a/b.yml` |

### Container Health Checks
- `deploy/Dockerfile` defines a built-in `HEALTHCHECK` calling `http://localhost:8080/health` (dependency-aware: returns `200` when Redis/Kafka are healthy, `503` otherwise).
- For Kubernetes deployments, wire `livenessProbe` to `http://<pod>:9090/health` and `readinessProbe` to `http://<pod>:9090/ready`.

---

## Environment Variables

### Broker (`dynamq`)

| Variable | Default | Description |
|----------|---------|-------------|
| `ADMIN_API_KEY` | **Required** (no default) | Primary `ADMIN` API key (`X-API-Key` header, minimum 32 characters) for `/api/admin/*` |
| `ADMIN_VIEWER_API_KEY` | `""` (optional) | Read-only `VIEWER` API key (minimum 32 characters; used by `deploy/application.prod.yml` / `dynamq.admin.auth.keys`) |
| `ADMIN_CORS_ALLOWED_ORIGINS` / `ADMIN_CORS_ORIGINS` | `""` (fail-closed) | Comma-separated allowed CORS origins for browser Admin UI (wildcard `*` rejected) |
| `MQTT_AUTH_PROVIDER` | `simple` | MQTT authentication backend (`simple` or `redis`) |
| `MQTT_ACL_PROVIDER` | `simple` | MQTT ACL backend (`simple` or `redis`); defaults to deny-by-default (`default-allow: false`) |
| `MQTT_AUTH_USERNAME` | `""` | Optional MQTT username loaded by `SimpleAuthProvider` (paired with `MQTT_AUTH_PASSWORD_HASH`) |
| `MQTT_AUTH_PASSWORD_HASH` | `""` | BCrypt hash (`$2a$`/`$2b$`/`$2y$`) for `MQTT_AUTH_USERNAME` |
| `MQTT_AUTH_USERS` | `""` | Optional comma- or newline-separated `username:bcrypt_hash` entries for `SimpleAuthProvider` |
| `NODE_NAME` | `${HOSTNAME:node-1}` | Unique cluster node identifier |
| `MQTT_PORT` | `1883` | MQTT TCP listener port override |
| `ADMIN_PORT` | `8080` | Admin REST API port override |
| `REDIS_URL` | `redis://localhost:6379` | Redis connection URI (sessions, subscriptions, retained, users, ACL, audit) |
| `REDIS_HOST` / `REDIS_PORT` | From `REDIS_URL` | Optional host/port overrides preserving URI credentials |
| `KAFKA_BOOTSTRAP_SERVERS` | `localhost:9092` | Kafka bootstrap servers for data routes and command consumer |
| `DYNAMQ_HAZELCAST_CLUSTER_NAME` | `dynamq-cluster` | Hazelcast cluster name |
| `DYNAMQ_HAZELCAST_MEMBERS` | `dynamq-1,dynamq-2,dynamq-3` | Comma-separated Hazelcast TCP/IP cluster members |
| `DYNAMQ_HAZELCAST_SPLIT_BRAIN_ENABLED` | `true` | Enable Hazelcast split-brain quorum protection |
| `DYNAMQ_HAZELCAST_QUORUM_SIZE` | `2` | Minimum cluster size for split-brain quorum |
| `DYNAMQ_HAZELCAST_SSL_ENABLED` | `false` | Enable TLS encryption between Hazelcast cluster members |
| `SSL_CERT_PATH` / `SSL_KEY_PATH` | `certs/server.crt` / `.key` | PEM certificate & private key paths when `dynamq.ssl.enabled=true` |
| `SSL_KEY_PASSWORD` / `SSL_CA_CERT_PATH` | `""` | Optional encrypted key password and CA bundle for mTLS |
| `JAVA_OPTS` | See `deploy/Dockerfile` | JVM heap, ZGC, direct memory, and Hazelcast config flags |

### Admin UI (`admin-ui`)

| Variable | Default | Description |
|----------|---------|-------------|
| `VITE_API_BASE` | `""` (same-origin `/api/` proxy) | Runtime Admin API base URL injected into `/config.js` at startup |
| `VITE_API_KEY` | `""` (leave empty in prod) | Optional dev-only runtime API key; in production, enter keys via the UI settings modal |

---

## Key Phase 1 & Phase 2 YAML Configuration Options

Configured in `src/main/resources/application.yml` and `deploy/application.prod.yml`:

- **Kafka Command Consumer**: `dynamq.kafka.consumer.enabled` (`true`), `group-id`, `auto-offset-reset`, `enable-auto-commit`.
- **Admin RBAC & Audit**: `dynamq.admin.auth.keys` (`ADMIN` / `VIEWER`), `dynamq.admin.audit.max-entries` (`10000`).
- **Backpressure & Memory Bounds**: `dynamq.mqtt.outbound-write-queue-high-water-mark` (`256`), `backpressure-disconnect-threshold` (`100`), `max-inflight-messages` (`20`), `max-queued-messages` (`1000`), `max-subscriptions-per-client` (`1000`).
- **Bounded Retain Cache**: `dynamq.mqtt.retain-max-entries` (`10000`), `retain-max-payload-bytes` (`67108864`), `retain-ttl-seconds` (`86400`).
- **Session & Failover**: `dynamq.mqtt.session-expiry` (`86400`), automatic node-failure connection cleanup and LWT failover delivery via `NodeHealthMonitor`.

---

## Production Security Checklist

Before going live in production, verify every item below:

- [ ] **No hardcoded secrets**: `ADMIN_API_KEY` (and optional `ADMIN_VIEWER_API_KEY`) generated with >= 256 bits of entropy (`openssl rand -hex 32`) and injected via secret manager or `.env` excluded from Git.
- [ ] **Plaintext MQTT disabled**: Mount `deploy/application.prod.yml` with `dynamq.server.plaintext-enabled: false` and `dynamq.ssl.enabled: true` (TLS 1.2/1.3).
- [ ] **Fail-closed auth & ACL**: Keep `dynamq.auth.enabled: true`, `dynamq.auth.allow-legacy-plaintext: false`, `dynamq.acl.enabled: true`, `dynamq.acl.default-allow: false`, and `dynamq.security.allow-insecure-defaults: false`.
- [ ] **Scoped Admin RBAC**: Issue `VIEWER` keys for monitoring/read-only operators and reserve `ADMIN` keys for break-glass/automation; review `/api/admin/audit` regularly.
- [ ] **Admin UI key hygiene**: Leave `VITE_API_KEY` unset in production containers; restrict `ADMIN_CORS_ALLOWED_ORIGINS` to your exact Admin Console origin(s).
- [ ] **Non-root & least privilege**: Containers run as non-root (`dynamq` UID 1001, `nginx` UID 101) with `no-new-privileges:true`; expose only required external ports (keep `:9090` internal to your Prometheus network).
- [ ] **Cluster & proxy hardening**: Enable `DYNAMQ_HAZELCAST_SSL_ENABLED=true` across untrusted networks; enable `proxy_protocol on` in `deploy/nginx.conf` paired with `dynamq.server.proxy-protocol-enabled: true` (or configure `trusted-proxies`) for accurate per-IP rate limiting.
- [ ] **Load-test before cutover**: Run the benchmark suite (`docs/BENCHMARK.md`) against your staging cluster to validate throughput, p99 latency, and backpressure thresholds.
