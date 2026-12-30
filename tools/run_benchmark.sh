#!/usr/bin/env bash
# Opt-in DynaMQ MQTT Benchmark Runner wrapper
# Builds the shaded JAR if missing, then runs org.dynabot.benchmark.MqttBenchmarkRunner.
#
# Examples:
#   ./tools/run_benchmark.sh --host 127.0.0.1 --port 1883 --scenario all
#   ./tools/run_benchmark.sh --targets 127.0.0.1:1883,127.0.0.1:1884 --scenario pubsub --qos 1 --clients 50 --messages 100
#   ./tools/run_benchmark.sh --host 127.0.0.1 --port 1880 --scenario shared --subscribers 6 --messages 200 --json

set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
REPO_ROOT="$(cd "${SCRIPT_DIR}/.." && pwd)"
JAR_PATH="${REPO_ROOT}/target/DynaMQ-1.0-SNAPSHOT.jar"

if [[ ! -f "${JAR_PATH}" ]]; then
    echo "Shaded JAR not found at ${JAR_PATH}; building with Maven..."
    (cd "${REPO_ROOT}" && mvn -B -DskipTests package)
fi

exec java ${BENCH_JAVA_OPTS:--Xms256m -Xmx1g} \
    -cp "${JAR_PATH}" \
    org.dynabot.benchmark.MqttBenchmarkRunner "$@"
