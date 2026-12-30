# DynaMQ Load Testing & Benchmark Guide

DynaMQ ships with a self-contained MQTT benchmark and load-testing harness built on Vert.x `MqttClient` (`org.dynabot.benchmark.MqttBenchmarkRunner`) plus a fast, deterministic JUnit 5 verification suite (`MqttBenchmarkSuiteTest`).

## 1. Fast Deterministic CI Verification Suite

The JUnit 5 verification suite runs automatically during `mvn -B verify` against embedded standalone and 2-node Hazelcast cluster brokers on ephemeral ports. You can run it directly with:

```bash
mvn -B test -Dtest=BenchmarkStatsTest,MqttBenchmarkSuiteTest
```

It deterministically verifies all five core areas:
1. **Multi-client concurrent connections & clean disconnect lifecycle**: connects concurrent clients, asserts 0 failures, positive connection rate, clean disconnect, and monotonic connect-latency percentiles.
2. **QoS 0 / QoS 1 / QoS 2 publish/subscribe throughput & latency percentiles**: measures end-to-end broker routing latency (`min`, `avg`, `p50`, `p95`, `p99`, `max`) and verifies 100% delivery for QoS 1 and QoS 2.
3. **Backpressure & memory-bound protection**: enforces tight `retain-max-entries`, `retain-max-payload-bytes`, `max-inflight-messages`, `max-queued-messages`, and `outbound-write-queue-high-water-mark` bounds, sends retained + streaming bursts, and verifies the retain store remains strictly within bounds while the broker stays responsive to new probe clients without OOM.
4. **Shared subscriptions (`$share/{group}/{filter}`) load-balancing**: verifies each message is delivered exactly once to the shared group and balanced across subscribers via round-robin dispatch.
5. **Multi-node Hazelcast cluster routing**: spins up a 2-node loopback cluster, publishes on Node A, consumes on Node B, and verifies 100% cross-node delivery and latency percentiles.

---

## 2. Opt-In High-Concurrency CLI Benchmarks

For heavy or sustained load tests against a running standalone broker or multi-node cluster, use the opt-in CLI runner (packaged inside the shaded JAR — no external dependencies required).

### Build the Shaded JAR (once)

```bash
mvn -B -DskipTests package
```

### Run via Helper Script or Java CLI

```bash
# View all CLI flags
./tools/run_benchmark.sh --help

# Or invoke directly from the shaded JAR
java -cp target/DynaMQ-1.0-SNAPSHOT.jar org.dynabot.benchmark.MqttBenchmarkRunner --help
```

### CLI Options

| Flag | Default | Description |
|------|---------|-------------|
| `--scenario <name>` | `all` | `connections`, `pubsub`, `shared`, `backpressure`, or `all` |
| `--host <host>` | `127.0.0.1` | MQTT broker host |
| `--port <port>` | `1883` | MQTT broker port (single target) |
| `--ports <p1,p2,...>` | — | Multiple ports on `--host` for multi-node cluster runs (e.g., `1883,1884,1885`) |
| `--targets <h:p,h:p>` | — | Comma-separated `host:port` targets for multi-host cluster runs |
| `--clients <n>` | `20` | Number of concurrent clients (connections scenario) or publishers (pubsub/shared) |
| `--subscribers <n>` | `4` | Number of subscribers for `pubsub` / `shared` scenarios |
| `--messages <n>` | `50` | Messages published per publisher client |
| `--qos <0\|1\|2>` | `1` | MQTT QoS level for `pubsub` / `shared` scenarios |
| `--payload-bytes <n>` | `64` | Payload size in bytes (minimum 16 bytes; first 8 bytes carry monotonic nanosecond timestamp) |
| `--topic-prefix <prefix>` | `bench/dynamq` | Topic prefix for benchmark topics |
| `--shared-group <group>` | `workers` | Group name for `$share/{group}/{filter}` |
| `--username <user>` | — | Optional MQTT username (when `dynamq.auth.enabled=true`) |
| `--password <pass>` | — | Optional MQTT password |
| `--ssl` | `false` | Enable TLS for MQTT client connections (e.g., port `8883`) |
| `--timeout <seconds>` | `30` | Timeout per scenario |
| `--json` | `false` | Emit structured JSON output for CI/dashboard ingestion |

---

## 3. Running Standalone vs. Cluster Benchmarks

### Standalone Broker

```bash
# Run all scenarios against a local broker on port 1883
./tools/run_benchmark.sh \
  --host 127.0.0.1 --port 1883 \
  --username bench-user --password bench-pass \
  --scenario all --clients 100 --subscribers 8 --messages 100 --qos 1

# Compare QoS 0, QoS 1, and QoS 2 throughput & latency
for qos in 0 1 2; do
  ./tools/run_benchmark.sh --host 127.0.0.1 --port 1883 \
    --username bench-user --password bench-pass \
    --scenario pubsub --qos "$qos" --clients 50 --subscribers 4 --messages 200
done

# Shared subscription load-balancing benchmark
./tools/run_benchmark.sh --host 127.0.0.1 --port 1883 \
  --username bench-user --password bench-pass \
  --scenario shared --subscribers 6 --clients 4 --messages 500 --qos 1 --shared-group ingest
```

### Multi-Node Cluster (Direct Node-to-Node or Load Balancer)

When multiple `--ports` or `--targets` are supplied, the `pubsub` scenario automatically connects publishers to `target[0]` and subscribers to `target[1..N-1]` to explicitly measure cross-node Hazelcast/Redis routing overhead:

```bash
# Direct multi-node cluster benchmark (publishers on node-1, subscribers on node-2 & node-3)
./tools/run_benchmark.sh \
  --targets 10.0.1.10:1883,10.0.1.11:1883,10.0.1.12:1883 \
  --username bench-user --password bench-pass \
  --scenario pubsub --qos 1 --clients 50 --subscribers 10 --messages 200 --json

# Or target the Nginx MQTT load balancer (deploy/docker-compose.yml exposes 1880 -> 1883)
./tools/run_benchmark.sh \
  --host 127.0.0.1 --port 1880 \
  --username bench-user --password bench-pass \
  --scenario all --clients 200 --subscribers 8 --messages 100
```

### TLS-Enabled Production Staging

```bash
./tools/run_benchmark.sh \
  --host staging-mqtt.example.com --port 8883 --ssl \
  --username bench-user --password bench-pass \
  --scenario pubsub --qos 1 --clients 100 --subscribers 4 --messages 100
```

*(Note: Ensure the benchmark MQTT user has ACL `publish` and `subscribe` permissions on `bench/dynamq/#` when `dynamq.acl.enabled=true`.)*

---

## 4. Interpreting Metrics & Prometheus Correlation

### CLI Report Fields

Example human-readable output:

```text
[pubsub-qos1] duration=412ms connected=6 disconnected=6 sent=200 received=800 failed=0 throughput=1941.7/s | latency: samples=800 min=0.42ms avg=2.15ms p50=1.84ms p95=4.90ms p99=8.12ms max=12.40ms
```

- **`throughput`**:
  - In `connections`: connection establishment rate (`conn/s`).
  - In `pubsub` / `shared`: delivered message throughput (`msg/s`) across subscribers.
  - In `backpressure`: published burst rate (`msg/s`).
- **`latency` (`p50` / `p95` / `p99`)**:
  - End-to-end broker routing latency measured in nanoseconds from publisher timestamp injection to subscriber receipt (single-JVM monotonic clock, zero NTP skew).
  - Watch the `p99 / p50` ratio: a sharp spike in `p99` typically indicates GC pauses (verify `-XX:+UseZGC`), outbound write-queue contention, or Redis/Kafka I/O saturation.
- **`details.perSubscriberCounts` (`shared` scenario)**:
  - For `$share/{group}/{filter}`, all subscribers should show closely balanced counts and total `received == expectedDeliveries` (zero duplicates).
- **`details.brokerResponsiveAfterBurst` (`backpressure` scenario)**:
  - Must be `true`, confirming that bounded retain caches and outbound backpressure protected the broker from OOM or event-loop starvation.

### Prometheus Metrics to Watch During Load Tests

Scrape `http://<broker>:9090/metrics` during benchmark runs and check:

- `dynamq_connections_active` / `dynamq_connections_rejected_total`: verify active connections return to baseline after disconnect and rate limits are not unintentionally rejecting test clients.
- `dynamq_mqtt_publish_latency_seconds_bucket`: server-side publish routing histogram.
- `dynamq_messages_dropped_total` and `dynamq_connections_backpressure_disconnects_total`: non-zero during slow-consumer/backpressure tests, confirming bounded protection is active.
- `dynamq_retain_evictions_total`: increments when retained bursts exceed `dynamq.mqtt.retain-max-entries` or `retain-max-payload-bytes`.
- `jvm_memory_used_bytes` and `jvm_gc_pause_seconds_max`: verify heap stays bounded under sustained load.

### Legacy Stress Scripts

Lightweight Node.js (`tools/stress_test.js`) and Python (`tools/stress_test.py`) stress scripts are also available in `tools/` for external client-stack testing, though `MqttBenchmarkRunner` is the recommended canonical suite because it measures exact p50/p95/p99 latency and supports shared subscriptions, backpressure, TLS, auth, and multi-node targets out of the box.
