package org.dynabot.benchmark;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;

/**
 * Configuration for {@link MqttBenchmarkRunner}.
 * Supports single-node and multi-node (cluster) target lists, QoS selection,
 * optional authentication/TLS, and scenario selection.
 */
public final class BenchmarkConfig {

    public record Target(String host, int port) {
        @Override
        public String toString() {
            return host + ":" + port;
        }
    }

    public static final String SCENARIO_CONNECTIONS = "connections";
    public static final String SCENARIO_PUBSUB = "pubsub";
    public static final String SCENARIO_SHARED = "shared";
    public static final String SCENARIO_BACKPRESSURE = "backpressure";
    public static final String SCENARIO_ALL = "all";

    private final List<Target> targets;
    private final String scenario;
    private final int clients;
    private final int subscribers;
    private final int messagesPerClient;
    private final int qos;
    private final int payloadBytes;
    private final String topicPrefix;
    private final String sharedGroup;
    private final String username;
    private final String password;
    private final boolean ssl;
    private final int timeoutSeconds;
    private final boolean jsonOutput;
    private final boolean helpRequested;

    private BenchmarkConfig(Builder builder) {
        this.targets = Collections.unmodifiableList(new ArrayList<>(builder.targets));
        this.scenario = builder.scenario;
        this.clients = builder.clients;
        this.subscribers = builder.subscribers;
        this.messagesPerClient = builder.messagesPerClient;
        this.qos = builder.qos;
        this.payloadBytes = builder.payloadBytes;
        this.topicPrefix = builder.topicPrefix;
        this.sharedGroup = builder.sharedGroup;
        this.username = builder.username;
        this.password = builder.password;
        this.ssl = builder.ssl;
        this.timeoutSeconds = builder.timeoutSeconds;
        this.jsonOutput = builder.jsonOutput;
        this.helpRequested = builder.helpRequested;
    }

    public static Builder builder() {
        return new Builder();
    }

    public List<Target> getTargets() {
        return targets;
    }

    public String getScenario() {
        return scenario;
    }

    public int getClients() {
        return clients;
    }

    public int getSubscribers() {
        return subscribers;
    }

    public int getMessagesPerClient() {
        return messagesPerClient;
    }

    public int getQos() {
        return qos;
    }

    public int getPayloadBytes() {
        return payloadBytes;
    }

    public String getTopicPrefix() {
        return topicPrefix;
    }

    public String getSharedGroup() {
        return sharedGroup;
    }

    public String getUsername() {
        return username;
    }

    public String getPassword() {
        return password;
    }

    public boolean isSsl() {
        return ssl;
    }

    public int getTimeoutSeconds() {
        return timeoutSeconds;
    }

    public boolean isJsonOutput() {
        return jsonOutput;
    }

    public boolean isHelpRequested() {
        return helpRequested;
    }

    /**
     * Parses CLI arguments into a {@link BenchmarkConfig}.
     */
    public static BenchmarkConfig fromArgs(String[] args) {
        Builder builder = builder();
        String host = "127.0.0.1";
        int port = 1883;
        String targetsArg = null;
        String portsArg = null;

        if (args != null) {
            for (int i = 0; i < args.length; i++) {
                String arg = args[i];
                switch (arg) {
                    case "-h":
                    case "--help":
                        builder.helpRequested(true);
                        break;
                    case "--host":
                        host = requireValue(args, ++i, arg);
                        break;
                    case "--port":
                        port = parsePositiveInt(requireValue(args, ++i, arg), arg);
                        break;
                    case "--ports":
                        portsArg = requireValue(args, ++i, arg);
                        break;
                    case "--targets":
                        targetsArg = requireValue(args, ++i, arg);
                        break;
                    case "--scenario":
                        builder.scenario(requireValue(args, ++i, arg).toLowerCase(Locale.ROOT));
                        break;
                    case "--clients":
                        builder.clients(parsePositiveInt(requireValue(args, ++i, arg), arg));
                        break;
                    case "--subscribers":
                        builder.subscribers(parsePositiveInt(requireValue(args, ++i, arg), arg));
                        break;
                    case "--messages":
                        builder.messagesPerClient(parsePositiveInt(requireValue(args, ++i, arg), arg));
                        break;
                    case "--qos":
                        int q = Integer.parseInt(requireValue(args, ++i, arg));
                        if (q < 0 || q > 2) {
                            throw new IllegalArgumentException("--qos must be 0, 1, or 2");
                        }
                        builder.qos(q);
                        break;
                    case "--payload-bytes":
                        builder.payloadBytes(Math.max(16, parsePositiveInt(requireValue(args, ++i, arg), arg)));
                        break;
                    case "--topic-prefix":
                        builder.topicPrefix(requireValue(args, ++i, arg));
                        break;
                    case "--shared-group":
                        builder.sharedGroup(requireValue(args, ++i, arg));
                        break;
                    case "--username":
                        builder.username(requireValue(args, ++i, arg));
                        break;
                    case "--password":
                        builder.password(requireValue(args, ++i, arg));
                        break;
                    case "--ssl":
                        builder.ssl(true);
                        break;
                    case "--timeout":
                        builder.timeoutSeconds(parsePositiveInt(requireValue(args, ++i, arg), arg));
                        break;
                    case "--json":
                        builder.jsonOutput(true);
                        break;
                    default:
                        throw new IllegalArgumentException("Unknown argument: " + arg);
                }
            }
        }

        List<Target> parsedTargets = new ArrayList<>();
        if (targetsArg != null && !targetsArg.isBlank()) {
            for (String item : targetsArg.split(",")) {
                String trimmed = item.trim();
                if (trimmed.isEmpty()) {
                    continue;
                }
                int colon = trimmed.lastIndexOf(':');
                if (colon <= 0 || colon == trimmed.length() - 1) {
                    throw new IllegalArgumentException("Invalid target '" + trimmed + "'; expected host:port");
                }
                String tHost = trimmed.substring(0, colon);
                int tPort = parsePositiveInt(trimmed.substring(colon + 1), "--targets");
                parsedTargets.add(new Target(tHost, tPort));
            }
        } else if (portsArg != null && !portsArg.isBlank()) {
            for (String item : portsArg.split(",")) {
                String trimmed = item.trim();
                if (!trimmed.isEmpty()) {
                    parsedTargets.add(new Target(host, parsePositiveInt(trimmed, "--ports")));
                }
            }
        } else {
            parsedTargets.add(new Target(host, port));
        }

        if (parsedTargets.isEmpty()) {
            throw new IllegalArgumentException("At least one broker target must be configured");
        }
        builder.targets(parsedTargets);
        return builder.build();
    }

    public static String usage() {
        return """
                DynaMQ MQTT Benchmark Runner
                Usage:
                  java -cp target/DynaMQ-1.0-SNAPSHOT.jar org.dynabot.benchmark.MqttBenchmarkRunner [options]

                Options:
                  --scenario <name>       Scenario: connections | pubsub | shared | backpressure | all (default: all)
                  --host <host>           MQTT broker host (default: 127.0.0.1)
                  --port <port>           MQTT broker port (default: 1883)
                  --ports <p1,p2,...>     Multiple ports on --host for cluster tests (e.g., 1883,1884)
                  --targets <h:p,h:p>     Comma-separated host:port targets for cluster tests
                  --clients <n>           Number of concurrent clients / publishers (default: 20)
                  --subscribers <n>       Number of subscribers for pubsub/shared scenarios (default: 4)
                  --messages <n>          Messages per publisher client (default: 50)
                  --qos <0|1|2>           MQTT QoS level for pubsub/shared scenarios (default: 1)
                  --payload-bytes <n>     Message payload size in bytes, minimum 16 (default: 64)
                  --topic-prefix <prefix> Topic prefix (default: bench/dynamq)
                  --shared-group <group>  Shared subscription group name (default: workers)
                  --username <user>       Optional MQTT username
                  --password <pass>       Optional MQTT password
                  --ssl                   Enable TLS for MQTT client connections
                  --timeout <seconds>     Scenario timeout in seconds (default: 30)
                  --json                  Emit structured JSON report
                  -h, --help              Show this help message
                """;
    }

    private static String requireValue(String[] args, int index, String flag) {
        if (index >= args.length) {
            throw new IllegalArgumentException("Missing value for " + flag);
        }
        return args[index];
    }

    private static int parsePositiveInt(String value, String flag) {
        try {
            int parsed = Integer.parseInt(value.trim());
            if (parsed <= 0) {
                throw new IllegalArgumentException(flag + " must be > 0, got: " + value);
            }
            return parsed;
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException("Invalid integer for " + flag + ": " + value, e);
        }
    }

    public static final class Builder {
        private List<Target> targets = List.of(new Target("127.0.0.1", 1883));
        private String scenario = SCENARIO_ALL;
        private int clients = 20;
        private int subscribers = 4;
        private int messagesPerClient = 50;
        private int qos = 1;
        private int payloadBytes = 64;
        private String topicPrefix = "bench/dynamq";
        private String sharedGroup = "workers";
        private String username;
        private String password;
        private boolean ssl;
        private int timeoutSeconds = 30;
        private boolean jsonOutput;
        private boolean helpRequested;

        public Builder targets(List<Target> targets) {
            this.targets = new ArrayList<>(targets);
            return this;
        }

        public Builder target(String host, int port) {
            this.targets = List.of(new Target(host, port));
            return this;
        }

        public Builder scenario(String scenario) {
            this.scenario = scenario;
            return this;
        }

        public Builder clients(int clients) {
            this.clients = clients;
            return this;
        }

        public Builder subscribers(int subscribers) {
            this.subscribers = subscribers;
            return this;
        }

        public Builder messagesPerClient(int messagesPerClient) {
            this.messagesPerClient = messagesPerClient;
            return this;
        }

        public Builder qos(int qos) {
            this.qos = qos;
            return this;
        }

        public Builder payloadBytes(int payloadBytes) {
            this.payloadBytes = Math.max(16, payloadBytes);
            return this;
        }

        public Builder topicPrefix(String topicPrefix) {
            this.topicPrefix = topicPrefix;
            return this;
        }

        public Builder sharedGroup(String sharedGroup) {
            this.sharedGroup = sharedGroup;
            return this;
        }

        public Builder username(String username) {
            this.username = username;
            return this;
        }

        public Builder password(String password) {
            this.password = password;
            return this;
        }

        public Builder ssl(boolean ssl) {
            this.ssl = ssl;
            return this;
        }

        public Builder timeoutSeconds(int timeoutSeconds) {
            this.timeoutSeconds = timeoutSeconds;
            return this;
        }

        public Builder jsonOutput(boolean jsonOutput) {
            this.jsonOutput = jsonOutput;
            return this;
        }

        public Builder helpRequested(boolean helpRequested) {
            this.helpRequested = helpRequested;
            return this;
        }

        public BenchmarkConfig build() {
            return new BenchmarkConfig(this);
        }
    }
}
