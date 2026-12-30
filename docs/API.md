# DynaMQ Admin REST API

Base URL (default): `http://localhost:8080` (configurable via `dynamq.admin.port` or the `ADMIN_PORT` environment variable).

## Authentication & RBAC

All `/api/admin/*` endpoints are protected by `AdminAuthHandler` when `dynamq.admin.auth.enabled` is `true` (enabled by default in `application.yml`, fail-closed on startup if no API key is configured).

Supply the API key configured via `dynamq.admin.auth.api-key` (`ADMIN_API_KEY`) or `dynamq.admin.auth.keys` (minimum 32 characters) using the **`X-API-Key` HTTP header**:

```http
X-API-Key: <your-api-key>
```

Query-parameter authentication (`?api-key=...`) is rejected with `401 Unauthorized` to prevent secrets from leaking into URLs, browser history, or access logs.

### Roles & Multi-Key Configuration

DynaMQ supports role-based access control (RBAC) with two roles:

| Role | Allowed HTTP Methods | Access Level |
|------|----------------------|--------------|
| `ADMIN` | `GET`, `HEAD`, `OPTIONS`, `POST`, `PUT`, `DELETE`, `PATCH` | Full read and write access |
| `VIEWER` | `GET`, `HEAD`, `OPTIONS` | Read-only access (mutating requests return `403 Forbidden`) |

Configure keys via `dynamq.admin.auth.keys` in `application.yml` alongside the backward-compatible `ADMIN_API_KEY` / `dynamq.admin.auth.api-key` (which automatically registers an `ADMIN` key named `default-admin`):

```yaml
dynamq:
  admin:
    auth:
      enabled: true
      api-key: ${ADMIN_API_KEY:}
      keys:
        - name: admin-primary
          key: ${ADMIN_PRIMARY_KEY:}
          role: ADMIN
        - name: ops-viewer
          key: ${ADMIN_VIEWER_API_KEY:}
          role: VIEWER
```

- Keys are verified using constant-time comparison (`MessageDigest.isEqual`).
- Non-secret actor metadata (`name` and `role`) is attached to the request context for audit logging; raw API keys are never logged or stored.
- `GET /health` does **not** require authentication.

### Authentication & Authorization Errors

| HTTP Status | Condition | Response Body |
|-------------|-----------|---------------|
| `401 Unauthorized` | Missing `X-API-Key` header | `{"error":true,"message":"API key required. Provide via X-API-Key header"}` |
| `401 Unauthorized` | Invalid API key | `{"error":true,"message":"Invalid API key"}` |
| `403 Forbidden` | `VIEWER` role attempting a mutating request (`POST`/`PUT`/`DELETE`/`PATCH`) | `{"error":true,"code":"FORBIDDEN","message":"Insufficient permissions: VIEWER role is read-only"}` |

## Unified Error Format

All error responses return `Content-Type: application/json` with:

```json
{
  "error": true,
  "message": "Description of the error"
}
```

---

## Public & Probe Endpoints

### `GET /health` (Admin API port `8080`, no auth required)

Dependency-aware health check probing enabled Redis and Kafka backends. Returns `200 OK` when healthy or `503 Service Unavailable` when any enabled dependency is `DOWN`.

**Response (`200 OK`):**
```json
{
  "status": "UP",
  "timestamp": "2026-01-01T00:00:00Z",
  "components": {
    "redis": {
      "status": "UP",
      "enabled": true
    },
    "kafka": {
      "status": "UP",
      "enabled": true,
      "bootstrapServers": "localhost:9092"
    }
  }
}
```

### Metrics Server Probes (Metrics port `9090`, no auth required)

- `GET http://<host>:9090/health` — Basic process liveness probe (`200 OK`, `{"status":"UP"}`).
- `GET http://<host>:9090/ready` — Dependency-aware readiness probe (`200 OK` with `"status":"READY"`, or `503 Service Unavailable`).
- `GET http://<host>:9090/metrics` — Prometheus text-format metrics scrape endpoint.

---

## Dashboard & Cluster

### `GET /api/admin/dashboard`

Returns high-level cluster statistics (`ADMIN` or `VIEWER`).

**Response (`200 OK`):**
```json
{
  "connectedClients": 42,
  "activeNodes": 3,
  "timestamp": "2026-01-01T00:00:00Z",
  "uptime": "1h 12m 5s",
  "version": "1.0.0"
}
```

### `GET /api/admin/cluster/nodes`

Returns active cluster nodes, heartbeat timestamps, and node memory metrics (`ADMIN` or `VIEWER`).

**Response (`200 OK`):**
```json
{
  "nodes": [
    {
      "nodeId": "dynamq-1",
      "status": "online",
      "lastHeartbeat": "2026-01-01T00:00:00Z",
      "memory": {}
    }
  ]
}
```

---

## Clients & Subscriptions

### `GET /api/admin/clients`

Lists MQTT client sessions (`ADMIN` or `VIEWER`).

**Query Parameters:**
- `onlineOnly` (optional, boolean): When `true`, returns only currently connected clients.

**Response (`200 OK`):**
```json
{
  "clients": [
    {
      "clientId": "sensor-001",
      "username": "device",
      "connectedAt": "2026-01-01 12:00:00",
      "nodeId": "dynamq-1",
      "cleanSession": true,
      "subscriptionCount": 2,
      "online": true
    }
  ]
}
```

### `GET /api/admin/clients/:clientId`

Returns detailed session information and active subscriptions for a single client (`ADMIN` or `VIEWER`).

**Responses:**
- `200 OK`: Client details including `subscriptions` array (`[{"topic": "...", "qos": 1}]`) and `subscriptionCount`.
- `404 Not Found`: `{"error":true,"message":"Client not found: <clientId>"}`

### `DELETE /api/admin/clients/:clientId`

Forcefully disconnects (kicks) a client across the cluster and clears its stored session and subscriptions (`ADMIN` only).

**Response (`200 OK`):**
```json
{
  "success": true,
  "message": "Client kicked: sensor-001"
}
```

### `GET /api/admin/subscriptions`

Lists all subscriptions grouped by client, including shared subscriptions (`$share/{group}/{filter}`) (`ADMIN` or `VIEWER`).

**Response (`200 OK`):**
```json
{
  "subscriptions": [
    {
      "clientId": "sensor-001",
      "topics": [
        {"topic": "sensors/+/temp", "qos": 1}
      ]
    }
  ]
}
```

---

## Retained Messages

### `GET /api/admin/retained`

Lists retained MQTT messages with cursor-based pagination and optional topic prefix filtering (`ADMIN` or `VIEWER`).

**Query Parameters:**
- `prefix` (optional, string): Filter retained messages whose topic starts with this prefix.
- `cursor` (optional, string, default `"0"`): Pagination cursor returned from the previous page.
- `limit` (optional, integer, default `100`, max `500`): Maximum number of entries to return.

**Response (`200 OK`):**
```json
{
  "messages": [
    {
      "topic": "sensors/room1/temp",
      "payload": "22.5",
      "payloadBase64": "MjIuNQ==",
      "payloadSize": 4,
      "qos": 1,
      "timestamp": 1735689600000
    }
  ],
  "cursor": "0",
  "nextCursor": "0",
  "limit": 100,
  "hasMore": false
}
```

### `DELETE /api/admin/retained/*` and `DELETE /api/admin/retained?topic=<topic>`

Deletes a retained message through `RetainMessageStore` and propagates cluster-wide cache invalidation (`ADMIN` only). Both wildcard path form (`DELETE /api/admin/retained/sensors/room1/temp`) and query-parameter form (`DELETE /api/admin/retained?topic=sensors/room1/temp`, recommended for topics containing special characters) are supported.

**Responses:**
- `200 OK`:
  ```json
  {
    "success": true,
    "topic": "sensors/room1/temp",
    "message": "Retained message deleted: sensors/room1/temp"
  }
  ```
- `400 Bad Request`: `{"error":true,"message":"Topic is required"}`

---

## MQTT Users

Manage MQTT client credentials stored in Redis (`RedisAuthProvider`) with off-event-loop BCrypt password hashing. Passwords and password hashes are never returned in API responses.

### `GET /api/admin/users`

Lists MQTT usernames using non-blocking Redis `SCAN` pagination (`ADMIN` or `VIEWER`).

**Query Parameters:**
- `cursor` (optional, string, default `"0"`): Redis SCAN cursor.
- `limit` (optional, integer, default `100`, max `500`): Maximum number of users to return.

**Response (`200 OK`):**
```json
{
  "users": [
    {"username": "device-01"},
    {"username": "gateway-02"}
  ],
  "cursor": "0",
  "nextCursor": "0",
  "limit": 100,
  "hasMore": false
}
```

### `POST /api/admin/users`

Creates or updates an MQTT user (`ADMIN` only). Passwords are hashed off the Vert.x event loop using BCrypt (`dynamq.auth.bcrypt-cost`).

**Request Body (`application/json`):**
```json
{
  "username": "device-01",
  "password": "strong-device-password"
}
```

Validation rules:
- `username`: required, non-blank, at most 128 characters, no whitespace.
- `password`: required, non-empty string.

**Response (`201 Created`):**
```json
{
  "success": true,
  "user": {
    "username": "device-01"
  }
}
```

### `DELETE /api/admin/users/:username`

Deletes an MQTT user (`ADMIN` only).

**Responses:**
- `200 OK`: `{"success":true,"message":"User deleted: device-01"}`
- `404 Not Found`: `{"error":true,"message":"User not found: device-01"}`

---

## Operation Audit Logs

All mutating Admin API requests (`POST`, `PUT`, `DELETE`, `PATCH`) are automatically audited by `AdminAuditHandler`, including denied `401` and `403` attempts. Audit records are stored newest-first in Redis (or in-memory fallback when Redis is disabled) and bounded by `dynamq.admin.audit.max-entries` (default `10000`). Sensitive fields (API keys, passwords, and request bodies) are never persisted.

### `GET /api/admin/audit`

Returns paginated operation audit log entries (`ADMIN` or `VIEWER`).

**Query Parameters:**
- `cursor` (optional, string, default `"0"`): Pagination offset cursor.
- `limit` (optional, integer, default `100`, max `500`): Maximum entries to return.

**Response (`200 OK`):**
```json
{
  "entries": [
    {
      "id": "b1c2d3e4-...",
      "timestamp": "2026-01-01T12:00:00Z",
      "actor": "default-admin",
      "role": "ADMIN",
      "method": "POST",
      "path": "/api/admin/users",
      "resource": "users",
      "statusCode": 201,
      "outcome": "SUCCESS"
    }
  ],
  "cursor": "0",
  "nextCursor": "0",
  "limit": 100,
  "hasMore": false
}
```

`outcome` values: `SUCCESS` (`2xx`/`3xx`), `DENIED` (`401`/`403`), `FAILURE` (other `4xx`/`5xx`).

---

## ACL Rules

### `GET /api/admin/acl/rules`

Lists all configured ACL rules (`ADMIN` or `VIEWER`).

**Response (`200 OK`):**
```json
{
  "rules": [
    {
      "id": "uuid",
      "clientIdPattern": "*",
      "usernamePattern": "*",
      "action": "publish",
      "topicPattern": "sensors/#",
      "allow": true,
      "priority": 10
    }
  ]
}
```

### `POST /api/admin/acl/rules`

Creates a new ACL rule sorted by descending `priority` (`ADMIN` only).

**Request Body (`application/json`):**
```json
{
  "clientIdPattern": "*",
  "usernamePattern": "*",
  "action": "publish",
  "topicPattern": "sensors/#",
  "allow": true,
  "priority": 10
}
```

All fields are optional and default to `clientIdPattern: "*"`, `usernamePattern: "*"`, `action: "*"`, `topicPattern: "#"`, `allow: true`, `priority: 0`.

**Response (`200 OK`):**
```json
{
  "success": true,
  "rule": { "...": "..." }
}
```

### `DELETE /api/admin/acl/rules/:ruleId`

Deletes an ACL rule by ID (`ADMIN` only).

**Responses:**
- `200 OK`: `{"success":true,"message":"Rule deleted"}`
- `404 Not Found`: `{"error":true,"message":"Rule not found"}`

---

## Data Routes (MQTT to Kafka)

### `GET /api/admin/routes`

Lists all MQTT-to-Kafka data routes (`ADMIN` or `VIEWER`).

**Response (`200 OK`):**
```json
{
  "routes": [],
  "total": 0,
  "enabled": 0
}
```

### `POST /api/admin/routes`

Creates a new data route (`ADMIN` only).

**Request Body (`application/json`):**
```json
{
  "mqttTopicPattern": "sensors/+/temp",
  "kafkaTopic": "iot-temperature",
  "enabled": true,
  "transformType": "JSON_WRAP",
  "description": "Forward temperature readings"
}
```

Supported `transformType` values: `JSON_WRAP` (default), `PASSTHROUGH`, `EXTRACT_JSON`.

### `PUT /api/admin/routes/:routeId`

Updates an existing data route (`ADMIN` only).

### `DELETE /api/admin/routes/:routeId`

Deletes a data route by ID (`ADMIN` only).

### `PUT /api/admin/routes/:routeId/toggle`

Toggles a data route's `enabled` state (`ADMIN` only).

---

## Kafka

### `GET /api/admin/kafka/config`

Returns the active Kafka bridge configuration (`ADMIN` or `VIEWER`).

**Response (`200 OK`):**
```json
{
  "enabled": true,
  "bootstrapServers": "localhost:9092",
  "topicPrefix": "dynamq.",
  "producer": {
    "acks": "all",
    "retries": 3,
    "batchSize": 32768,
    "lingerMs": 10
  }
}
```

### `GET /api/admin/kafka/status`

Probes Kafka broker reachability and returns integration status (`ADMIN` or `VIEWER`). Returns `200 OK` when healthy or disabled, `503 Service Unavailable` when enabled and unreachable.

**Response (`200 OK`):**
```json
{
  "status": "UP",
  "enabled": true,
  "connected": true,
  "bootstrapServers": "localhost:9092",
  "routeCount": 2,
  "enabledRoutes": 1
}
```

---

## Metrics & Component Health

### `GET /api/admin/metrics/realtime`

Returns real-time connection, message, QoS, Kafka, subscription, JVM memory, CPU, and route metrics (`ADMIN` or `VIEWER`). Reads cluster-wide counters from Redis with automatic fallback to local node metrics.

### `GET /api/admin/health`

Authenticated dependency-aware health check for Redis and Kafka (`ADMIN` or `VIEWER`). Returns `200 OK` when healthy or `503 Service Unavailable` if any enabled dependency is `DOWN`.
