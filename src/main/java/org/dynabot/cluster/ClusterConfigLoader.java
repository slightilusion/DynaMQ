package org.dynabot.cluster;

import com.hazelcast.config.Config;
import com.hazelcast.config.XmlConfigBuilder;
import lombok.extern.slf4j.Slf4j;

import java.io.InputStream;
import java.util.Map;
import java.util.Properties;

/**
 * Loads Hazelcast cluster configuration from {@code cluster.xml} with
 * environment-driven overrides for discovery, TLS, and split-brain quorum.
 * Maintains backward-compatible defaults ({@code dynamq-1,dynamq-2,dynamq-3})
 * for local Docker Compose deployments.
 */
@Slf4j
public final class ClusterConfigLoader {

    public static final String DEFAULT_CLUSTER_NAME = "dynamq-cluster";
    public static final String DEFAULT_PORT = "5701";
    public static final String DEFAULT_MEMBERS = "dynamq-1,dynamq-2,dynamq-3";
    public static final String DEFAULT_QUORUM_SIZE = "2";

    private ClusterConfigLoader() {
    }

    /**
     * Load Hazelcast {@link Config} using current environment variables and system properties.
     */
    public static Config loadConfig() {
        return loadConfig(System.getenv(), System.getProperties());
    }

    /**
     * Load Hazelcast {@link Config} using explicit environment and system property maps.
     * Package-private/public for deterministic testing.
     */
    public static Config loadConfig(Map<String, String> env, Properties sysProps) {
        Properties props = buildProperties(env, sysProps);

        try (InputStream is = ClusterConfigLoader.class.getClassLoader().getResourceAsStream("cluster.xml")) {
            if (is == null) {
                throw new IllegalStateException("cluster.xml not found on classpath");
            }
            XmlConfigBuilder builder = new XmlConfigBuilder(is);
            builder.setProperties(props);
            Config config = builder.build();

            log.info("Loaded Hazelcast config: cluster={}, tcpIp={}, members={}, kubernetes={}, ssl={}, splitBrain={} (quorum={})",
                    config.getClusterName(),
                    config.getNetworkConfig().getJoin().getTcpIpConfig().isEnabled(),
                    config.getNetworkConfig().getJoin().getTcpIpConfig().getMembers(),
                    config.getNetworkConfig().getJoin().getKubernetesConfig().isEnabled(),
                    config.getNetworkConfig().getSSLConfig().isEnabled(),
                    props.getProperty("dynamq.hazelcast.splitbrain.enabled"),
                    props.getProperty("dynamq.hazelcast.quorum.size"));
            return config;
        } catch (Exception e) {
            throw new IllegalStateException("Failed to load Hazelcast cluster.xml configuration", e);
        }
    }

    static Properties buildProperties(Map<String, String> env, Properties sysProps) {
        Properties props = new Properties();

        String clusterName = resolve(env, sysProps, "dynamq.hazelcast.cluster.name",
                DEFAULT_CLUSTER_NAME, "DYNAMQ_HAZELCAST_CLUSTER_NAME", "HAZELCAST_CLUSTER_NAME");
        String port = resolve(env, sysProps, "dynamq.hazelcast.port",
                DEFAULT_PORT, "DYNAMQ_HAZELCAST_PORT", "HAZELCAST_PORT");
        String k8sEnabled = resolve(env, sysProps, "dynamq.hazelcast.kubernetes.enabled",
                "false", "DYNAMQ_HAZELCAST_KUBERNETES_ENABLED", "HAZELCAST_KUBERNETES_ENABLED");
        String defaultTcpIpEnabled = Boolean.parseBoolean(k8sEnabled) ? "false" : "true";
        String tcpIpEnabled = resolve(env, sysProps, "dynamq.hazelcast.tcpip.enabled",
                defaultTcpIpEnabled, "DYNAMQ_HAZELCAST_TCPIP_ENABLED", "HAZELCAST_TCPIP_ENABLED");
        String members = resolve(env, sysProps, "dynamq.hazelcast.members",
                DEFAULT_MEMBERS, "DYNAMQ_HAZELCAST_MEMBERS", "HAZELCAST_MEMBERS");
        String k8sNamespace = resolve(env, sysProps, "dynamq.hazelcast.kubernetes.namespace",
                "default", "DYNAMQ_HAZELCAST_KUBERNETES_NAMESPACE", "HAZELCAST_KUBERNETES_NAMESPACE");
        String k8sService = resolve(env, sysProps, "dynamq.hazelcast.kubernetes.service",
                "dynamq", "DYNAMQ_HAZELCAST_KUBERNETES_SERVICE", "HAZELCAST_KUBERNETES_SERVICE");

        String sslEnabled = resolve(env, sysProps, "dynamq.hazelcast.ssl.enabled",
                "false", "DYNAMQ_HAZELCAST_SSL_ENABLED", "HAZELCAST_SSL_ENABLED");
        String sslProtocol = resolve(env, sysProps, "dynamq.hazelcast.ssl.protocol",
                "TLSv1.3", "DYNAMQ_HAZELCAST_SSL_PROTOCOL", "HAZELCAST_SSL_PROTOCOL");
        String sslKeystore = resolve(env, sysProps, "dynamq.hazelcast.ssl.keystore",
                "", "DYNAMQ_HAZELCAST_SSL_KEYSTORE", "HAZELCAST_SSL_KEYSTORE");
        String sslKeystorePassword = resolve(env, sysProps, "dynamq.hazelcast.ssl.keystore.password",
                "", "DYNAMQ_HAZELCAST_SSL_KEYSTORE_PASSWORD", "HAZELCAST_SSL_KEYSTORE_PASSWORD");
        String sslTruststore = resolve(env, sysProps, "dynamq.hazelcast.ssl.truststore",
                "", "DYNAMQ_HAZELCAST_SSL_TRUSTSTORE", "HAZELCAST_SSL_TRUSTSTORE");
        String sslTruststorePassword = resolve(env, sysProps, "dynamq.hazelcast.ssl.truststore.password",
                "", "DYNAMQ_HAZELCAST_SSL_TRUSTSTORE_PASSWORD", "HAZELCAST_SSL_TRUSTSTORE_PASSWORD");
        String sslMutualAuth = resolve(env, sysProps, "dynamq.hazelcast.ssl.mutual.auth",
                "OPTIONAL", "DYNAMQ_HAZELCAST_SSL_MUTUAL_AUTH", "HAZELCAST_SSL_MUTUAL_AUTH");

        String splitBrainEnabled = resolve(env, sysProps, "dynamq.hazelcast.splitbrain.enabled",
                "true", "DYNAMQ_HAZELCAST_SPLIT_BRAIN_ENABLED", "HAZELCAST_SPLIT_BRAIN_ENABLED");
        String quorumSize = resolve(env, sysProps, "dynamq.hazelcast.quorum.size",
                DEFAULT_QUORUM_SIZE, "DYNAMQ_HAZELCAST_QUORUM_SIZE", "HAZELCAST_QUORUM_SIZE");
        String cpMemberCount = resolve(env, sysProps, "dynamq.hazelcast.cp.member.count",
                "0", "DYNAMQ_HAZELCAST_CP_MEMBER_COUNT", "HAZELCAST_CP_MEMBER_COUNT");

        props.setProperty("dynamq.hazelcast.cluster.name", clusterName);
        props.setProperty("dynamq.hazelcast.port", port);
        props.setProperty("dynamq.hazelcast.tcpip.enabled", tcpIpEnabled);
        props.setProperty("dynamq.hazelcast.members", members);
        props.setProperty("dynamq.hazelcast.kubernetes.enabled", k8sEnabled);
        props.setProperty("dynamq.hazelcast.kubernetes.namespace", k8sNamespace);
        props.setProperty("dynamq.hazelcast.kubernetes.service", k8sService);
        props.setProperty("dynamq.hazelcast.ssl.enabled", sslEnabled);
        props.setProperty("dynamq.hazelcast.ssl.protocol", sslProtocol);
        props.setProperty("dynamq.hazelcast.ssl.keystore", sslKeystore);
        props.setProperty("dynamq.hazelcast.ssl.keystore.password", sslKeystorePassword);
        props.setProperty("dynamq.hazelcast.ssl.truststore", sslTruststore);
        props.setProperty("dynamq.hazelcast.ssl.truststore.password", sslTruststorePassword);
        props.setProperty("dynamq.hazelcast.ssl.mutual.auth", sslMutualAuth);
        props.setProperty("dynamq.hazelcast.splitbrain.enabled", splitBrainEnabled);
        props.setProperty("dynamq.hazelcast.quorum.size", quorumSize);
        props.setProperty("dynamq.hazelcast.cp.member.count", cpMemberCount);

        return props;
    }

    private static String resolve(Map<String, String> env, Properties sysProps,
            String sysPropKey, String defaultValue, String... envKeys) {
        if (sysProps != null) {
            String val = sysProps.getProperty(sysPropKey);
            if (val != null && !val.isBlank()) {
                return val.trim();
            }
        }
        if (env != null) {
            for (String envKey : envKeys) {
                String val = env.get(envKey);
                if (val != null && !val.isBlank()) {
                    return val.trim();
                }
            }
        }
        return defaultValue;
    }
}
