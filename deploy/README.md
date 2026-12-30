# DynaMQ Cluster Deployment

## Quick Start

### Prerequisites
- Docker & Docker Compose (v2 recommended)
- Java 17+ and Maven 3.9+ (optional, for local verification outside Docker)
- Node.js 22+ (optional, for local Admin UI development)

### Build & Deploy

Both `deploy/Dockerfile` and `deploy/Dockerfile.admin-ui` use multi-stage builds and run as dedicated non-root users, so no pre-built host artifacts in `target/` are required:

```bash
# 1. Start the cluster from the repository root
cd deploy
docker compose up -d --build

# 2. Check container status
docker compose ps
```

For production deployments using pre-published GHCR images (`ghcr.io/slightilusion/dynamq` and `ghcr.io/slightilusion/dynamq-admin-ui`):

```bash
cd deploy
docker compose -f docker-compose.prod.yml up -d
```

### Ports

| Service | Host Port | Container Port | Description |
|---------|-----------|----------------|-------------|
| MQTT (LB) | 1880 | 1883 | Load Balanced MQTT (`docker-compose.yml`) |
| MQTT (Node 1 / Server A) | 1883 | 1883 | MQTT Broker (`docker-compose-server-a.yml`) |
| MQTT (Node 2 / Server A) | 1884 | 1883 | MQTT Broker (`docker-compose-server-a.yml`) |
| MQTT (Node 3 / Server B) | 1885 | 1883 | MQTT Broker (`docker-compose-server-b.yml`) |
| Admin API (LB) | 8000 | 8080 | Load Balanced Admin REST API |
| Admin API (Node 1 / Server A) | 8080 | 8080 | Admin REST API |
| Admin API (Node 2 / Server A) | 8081 | 8080 | Admin REST API |
| Admin API (Node 3 / Server B) | 8082 | 8080 | Admin REST API |
| Admin UI | 3000 | 8080 | Non-root Nginx Web Console |
| Metrics (per broker node) | 9090 | 9090 | Prometheus `/metrics` Endpoint |
| Redis (external) | 6379 | 6379 | Distributed State Store |

### Architecture

```
                   ┌─────────────────┐
                   │   Admin UI      │
                   │   :3000 -> :8080│
                   └────────┬────────┘
                            │
                   ┌────────▼────────┐
                   │   Nginx LB      │
                   │ :1880 / :8000   │
                   └────────┬────────┘
                            │
          ┌─────────────────┼─────────────────┐
          │                 │                 │
    ┌───────────┐    ┌───────────┐    ┌───────────┐
    │ DynaMQ-1  │    │ DynaMQ-2  │    │ DynaMQ-3  │
    │ :1883/8080│    │ :1883/8080│    │ :1883/8080│
    └─────┬─────┘    └─────┬─────┘    └─────┬─────┘
          └─────────────────┼─────────────────┘
                            │
                     ┌──────▼──────┐
                     │    Redis    │
                     │    :6379    │
                     └─────────────┘
```

### Commands

```bash
# View logs
docker compose logs -f dynamq-1

# Stop cluster
docker compose down

# Rebuild images cleanly
docker compose build --no-cache
```

### Environment Variables

#### Broker (`dynamq`)

| Variable | Default | Description |
|----------|---------|-------------|
| `NODE_NAME` | `${HOSTNAME:node-1}` | Unique cluster node identifier (overrides `HOSTNAME` and `dynamq.cluster.node-name`) |
| `HOSTNAME` | `node-1` | Fallback node identifier when `NODE_NAME` is unset |
| `MQTT_PORT` | `1883` | MQTT TCP listener port (overrides `dynamq.server.port`) |
| `ADMIN_PORT` | `8080` | Admin REST API port (overrides `dynamq.admin.port`) |
| `REDIS_HOST` | From `dynamq.redis.connection-string` (`localhost`) | Overrides the host in the Redis connection URI while preserving credentials |
| `REDIS_PORT` | From `dynamq.redis.connection-string` (`6379`) | Overrides the port in the Redis connection URI |
| `ADMIN_API_KEY` | `""` (required when admin auth is enabled) | API key required in `X-API-Key` for `/api/admin/*` routes |
| `MQTT_AUTH_PROVIDER` | `simple` | MQTT authentication backend (`simple` or `redis`) |
| `MQTT_ACL_PROVIDER` | `simple` | MQTT ACL backend (`simple` or `redis`); defaults to deny-by-default (`default-allow: false`) |
| `MQTT_AUTH_USERNAME` | `""` | Optional MQTT username loaded by `SimpleAuthProvider` (paired with `MQTT_AUTH_PASSWORD_HASH`) |
| `MQTT_AUTH_PASSWORD_HASH` | `""` | BCrypt hash (`$2a$`/`$2b$`/`$2y$`) for `MQTT_AUTH_USERNAME` |
| `MQTT_AUTH_USERS` | `""` | Optional comma- or newline-separated `username:bcrypt_hash` entries for `SimpleAuthProvider` |
| `JAVA_OPTS` | See `deploy/Dockerfile` | JVM heap, GC, and Hazelcast config flags |

#### Admin UI (`admin-ui`)

| Variable | Default | Description |
|----------|---------|-------------|
| `VITE_API_BASE` | `""` (same-origin `/api/` proxy) | Runtime Admin API base URL injected into `/config.js` at container startup |
| `VITE_API_KEY` | `""` (optional) | Optional runtime Admin API key injected into `/config.js` at container startup |
