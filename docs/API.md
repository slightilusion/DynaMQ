# DynaMQ Admin REST API

Base URL (default): `http://localhost:8080` (configurable via `dynamq.admin.port` or the `ADMIN_PORT` environment variable).

## Authentication

All `/api/admin/*` endpoints are protected by `AdminAuthHandler` when `dynamq.admin.auth.enabled` is `true` (enabled by default in `application.yml`).

Supply the API key configured via `dynamq.admin.auth.api-key` (or `ADMIN_API_KEY`, minimum 32 characters) using the `X-API-Key` HTTP header:

- **HTTP Header**: `X-API-Key: <your-api-key>`

Query-parameter authentication (`?api-key=...`) is rejected with `401 Unauthorized` to prevent secrets from leaking into URLs, browser history, or access logs.

`GET /health` does **not** require authentication.

### Authentication Errors

| HTTP Status | Condition | Response Body |
|-------------|-----------|---------------|
| `401 Unauthorized` | Missing API key | `{"error":true,"message":"API key required. Provide via X-API-Key header"}` |
| `403 Forbidden` | Invalid API key | `{"error":true,"message":"Invalid API key"}` |

## Unified Error Format

All error responses return `Content-Type: application/json` with:

```json
{
  "error": true,
  "message": "Description of the error"
}
```

---

## Public Endpoints

### `GET /health`

Basic liveness probe (no authentication required).

**Response (`200 OK`):**
```json
{"status":"UP"}
```

---

## Dashboard & Cluster

### `GET /api/admin/dashboard`

Returns high-level cluster statistics.

**Response (`200 OK`):**
```json
{
  "connectedClients": 42,
  "activeNodes": 3,
  "timestamp": "2026-01-01T00:00:00Z",
  "uptime": "N/A",
  "version": "1.0.0"
}
```

### `GET /api/admin/cluster/nodes`

Returns active cluster nodes, heartbeat timestamps, and node memory metrics.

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

Lists MQTT client sessions.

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

Returns detailed session information and active subscriptions for a single client.

**Path Parameters:**
- `clientId`: MQTT client identifier.

**Responses:**
- `200 OK`: Client details including `subscriptions` array (`[{"topic": "...", "qos": 1}]`) and `subscriptionCount`.
- `404 Not Found`: `{"error":true,"message":"Client not found: <clientId>"}`

### `DELETE /api/admin/clients/:clientId`

Forcefully disconnects (kicks) a client across the cluster and clears its stored session and subscriptions.

**Path Parameters:**
- `clientId`: MQTT client identifier.

**Response (`200 OK`):**
```json
{
  "success": true,
  "message": "Client kicked: sensor-001"
}
```

### `GET /api/admin/subscriptions`

Lists all subscriptions grouped by client.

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

## ACL Rules

### `GET /api/admin/acl/rules`

Lists all configured ACL rules.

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

Creates a new ACL rule (sorted by descending `priority`).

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

Deletes an ACL rule by ID.

**Path Parameters:**
- `ruleId`: ACL rule identifier.

**Responses:**
- `200 OK`: `{"success":true,"message":"Rule deleted"}`
- `404 Not Found`: `{"error":true,"message":"Rule not found"}`

---

## Data Routes (MQTT to Kafka)

### `GET /api/admin/routes`

Lists all MQTT-to-Kafka data routes.

**Response (`200 OK`):**
```json
{
  "routes": [],
  "total": 0,
  "enabled": 0
}
```

### `POST /api/admin/routes`

Creates a new data route.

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

**Response (`200 OK`):**
```json
{
  "success": true,
  "route": { "...": "..." }
}
```

### `PUT /api/admin/routes/:routeId`

Updates an existing data route.

**Path Parameters:**
- `routeId`: Route identifier.

**Request Body (`application/json`):** Any subset of `mqttTopicPattern`, `kafkaTopic`, `enabled`, `transformType`, `description`.

**Responses:**
- `200 OK`: `{"success":true,"route":{...}}`
- `404 Not Found`: `{"error":true,"message":"Route not found"}`

### `DELETE /api/admin/routes/:routeId`

Deletes a data route by ID.

**Responses:**
- `200 OK`: `{"success":true,"message":"Route deleted"}`
- `404 Not Found`: `{"error":true,"message":"Route not found"}`

### `PUT /api/admin/routes/:routeId/toggle`

Toggles a data route's `enabled` state.

**Responses:**
- `200 OK`: `{"success":true,"route":{...}}`
- `404 Not Found`: `{"error":true,"message":"Route not found: <routeId>"}`

---

## Kafka

### `GET /api/admin/kafka/config`

Returns the active Kafka bridge configuration.

**Response (`200 OK`):**
```json
{
  "enabled": true,
  "bootstrapServers": "localhost:9092",
  "topicPrefix": "dynamq.",
  "producer": {
    "acks": "0",
    "retries": 3,
    "batchSize": 32768,
    "lingerMs": 10
  }
}
```

### `GET /api/admin/kafka/status`

Returns Kafka integration status and active route counts.

**Response (`200 OK`):**
```json
{
  "connected": true,
  "bootstrapServers": "localhost:9092",
  "routeCount": 2,
  "enabledRoutes": 1
}
```

---

## Metrics & Component Health

### `GET /api/admin/metrics/realtime`

Returns real-time connection, message, QoS, Kafka, subscription, JVM memory, CPU, and route metrics (reads cluster-wide counters from Redis with automatic fallback to local node metrics).

### `GET /api/admin/health`

Returns detailed component health for Redis and Kafka.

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
