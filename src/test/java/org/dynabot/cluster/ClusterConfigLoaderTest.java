package org.dynabot.cluster;

import com.hazelcast.config.Config;
import com.hazelcast.config.SplitBrainProtectionConfig;
import com.hazelcast.splitbrainprotection.SplitBrainProtectionOn;
import org.junit.jupiter.api.Test;

import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Properties;

import static org.junit.jupiter.api.Assertions.*;

class ClusterConfigLoaderTest {

    @Test
    void loadsDefaultDockerComposeCompatibleConfig() {
        Config config = ClusterConfigLoader.loadConfig(Collections.emptyMap(), new Properties());

        assertEquals("dynamq-cluster", config.getClusterName());
        assertEquals(5701, config.getNetworkConfig().getPort());
        assertFalse(config.getNetworkConfig().getJoin().getMulticastConfig().isEnabled());
        assertTrue(config.getNetworkConfig().getJoin().getTcpIpConfig().isEnabled());
        assertFalse(config.getNetworkConfig().getJoin().getKubernetesConfig().isEnabled());

        List<String> members = config.getNetworkConfig().getJoin().getTcpIpConfig().getMembers();
        assertTrue(members.contains("dynamq-1"), "Default members must include dynamq-1: " + members);
        assertTrue(members.contains("dynamq-2"), "Default members must include dynamq-2: " + members);
        assertTrue(members.contains("dynamq-3"), "Default members must include dynamq-3: " + members);

        SplitBrainProtectionConfig quorum = config.getSplitBrainProtectionConfig("dynamq-quorum");
        assertNotNull(quorum, "Split-brain protection config must be defined");
        assertTrue(quorum.isEnabled());
        assertEquals(2, quorum.getMinimumClusterSize());
        assertEquals(SplitBrainProtectionOn.READ_WRITE, quorum.getProtectOn());
    }

    @Test
    void supportsEnvironmentDrivenMembersTlsKubernetesAndQuorum() {
        Map<String, String> env = new HashMap<>();
        env.put("DYNAMQ_HAZELCAST_CLUSTER_NAME", "prod-mqtt");
        env.put("DYNAMQ_HAZELCAST_PORT", "5801");
        env.put("DYNAMQ_HAZELCAST_KUBERNETES_ENABLED", "true");
        env.put("DYNAMQ_HAZELCAST_KUBERNETES_NAMESPACE", "iot-prod");
        env.put("DYNAMQ_HAZELCAST_KUBERNETES_SERVICE", "dynamq-headless");
        env.put("DYNAMQ_HAZELCAST_SSL_ENABLED", "true");
        env.put("DYNAMQ_HAZELCAST_SSL_KEYSTORE", "/etc/certs/keystore.jks");
        env.put("DYNAMQ_HAZELCAST_SSL_TRUSTSTORE", "/etc/certs/truststore.jks");
        env.put("DYNAMQ_HAZELCAST_QUORUM_SIZE", "3");

        Config config = ClusterConfigLoader.loadConfig(env, new Properties());

        assertEquals("prod-mqtt", config.getClusterName());
        assertEquals(5801, config.getNetworkConfig().getPort());
        assertFalse(config.getNetworkConfig().getJoin().getTcpIpConfig().isEnabled(),
                "TCP/IP joiner should auto-disable when Kubernetes discovery is enabled");
        assertTrue(config.getNetworkConfig().getJoin().getKubernetesConfig().isEnabled());
        assertEquals("iot-prod", config.getNetworkConfig().getJoin().getKubernetesConfig().getProperty("namespace"));
        assertEquals("dynamq-headless",
                config.getNetworkConfig().getJoin().getKubernetesConfig().getProperty("service-name"));

        assertTrue(config.getNetworkConfig().getSSLConfig().isEnabled());
        assertEquals("/etc/certs/keystore.jks", config.getNetworkConfig().getSSLConfig().getProperty("keyStore"));
        assertEquals("/etc/certs/truststore.jks", config.getNetworkConfig().getSSLConfig().getProperty("trustStore"));

        SplitBrainProtectionConfig quorum = config.getSplitBrainProtectionConfig("dynamq-quorum");
        assertNotNull(quorum);
        assertEquals(3, quorum.getMinimumClusterSize());
    }
}
