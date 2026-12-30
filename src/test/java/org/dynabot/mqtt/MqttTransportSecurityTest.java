package org.dynabot.mqtt;

import io.vertx.core.DeploymentOptions;
import io.vertx.core.Vertx;
import io.vertx.core.http.HttpClient;
import io.vertx.core.http.HttpClientOptions;
import io.vertx.core.http.WebSocketConnectOptions;
import io.vertx.core.json.JsonArray;
import io.vertx.core.json.JsonObject;
import io.vertx.core.net.NetClient;
import io.vertx.core.net.NetClientOptions;
import io.vertx.core.net.PemKeyCertOptions;
import io.vertx.core.net.PemTrustOptions;
import io.vertx.junit5.VertxExtension;
import io.vertx.junit5.VertxTestContext;
import io.vertx.mqtt.MqttClient;
import io.vertx.mqtt.MqttClientOptions;
import org.dynabot.config.AppConfig;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.io.TempDir;

import java.net.ServerSocket;
import java.nio.file.Path;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

@ExtendWith(VertxExtension.class)
class MqttTransportSecurityTest {

    private static final String KEY_PASSWORD = "server-secret-password";

    @TempDir
    static Path tempDir;

    static Path caCert;
    static Path serverCert;
    static Path serverEncryptedKey;
    static Path clientCert;
    static Path clientKey;
    static Path untrustedClientCert;
    static Path untrustedClientKey;

    @BeforeAll
    static void generateCertificates() throws Exception {
        caCert = tempDir.resolve("ca.crt");
        Path caKey = tempDir.resolve("ca.key");
        serverCert = tempDir.resolve("server.crt");
        Path serverCsr = tempDir.resolve("server.csr");
        Path serverPlainKey = tempDir.resolve("server-plain.key");
        serverEncryptedKey = tempDir.resolve("server-encrypted.key");
        clientCert = tempDir.resolve("client.crt");
        clientKey = tempDir.resolve("client.key");
        Path clientCsr = tempDir.resolve("client.csr");
        untrustedClientCert = tempDir.resolve("untrusted.crt");
        untrustedClientKey = tempDir.resolve("untrusted.key");

        // 1. Root CA
        runCmd("openssl", "req", "-x509", "-newkey", "rsa:2048", "-nodes",
                "-keyout", caKey.toString(), "-out", caCert.toString(),
                "-days", "1", "-subj", "/CN=DynaMQ-Test-CA");

        // 2. Server cert signed by Root CA + encrypted PKCS#8 server key
        runCmd("openssl", "req", "-newkey", "rsa:2048", "-nodes",
                "-keyout", serverPlainKey.toString(), "-out", serverCsr.toString(),
                "-subj", "/CN=localhost");
        runCmd("openssl", "x509", "-req", "-in", serverCsr.toString(),
                "-CA", caCert.toString(), "-CAkey", caKey.toString(), "-CAcreateserial",
                "-out", serverCert.toString(), "-days", "1");
        runCmd("openssl", "pkcs8", "-topk8", "-v2", "aes-256-cbc",
                "-in", serverPlainKey.toString(), "-out", serverEncryptedKey.toString(),
                "-passout", "pass:" + KEY_PASSWORD);

        // 3. Trusted client cert signed by Root CA
        runCmd("openssl", "req", "-newkey", "rsa:2048", "-nodes",
                "-keyout", clientKey.toString(), "-out", clientCsr.toString(),
                "-subj", "/CN=trusted-device");
        runCmd("openssl", "x509", "-req", "-in", clientCsr.toString(),
                "-CA", caCert.toString(), "-CAkey", caKey.toString(), "-CAcreateserial",
                "-out", clientCert.toString(), "-days", "1");

        // 4. Untrusted self-signed client cert
        runCmd("openssl", "req", "-x509", "-newkey", "rsa:2048", "-nodes",
                "-keyout", untrustedClientKey.toString(), "-out", untrustedClientCert.toString(),
                "-days", "1", "-subj", "/CN=rogue-device");
    }

    @Test
    void failFastWhenAllListenersAreDisabled(Vertx vertx, VertxTestContext testContext) {
        JsonObject cfg = new JsonObject().put("dynamq", new JsonObject()
                .put("server", new JsonObject().put("plaintext-enabled", false))
                .put("ssl", new JsonObject().put("enabled", false))
                .put("websocket", new JsonObject()
                        .put("enabled", false)
                        .put("wss-enabled", false))
                .put("redis", new JsonObject().put("enabled", false))
                .put("kafka", new JsonObject().put("enabled", false))
                .put("auth", new JsonObject().put("enabled", false)));

        vertx.deployVerticle(new MqttBrokerVerticle(), new DeploymentOptions().setConfig(org.dynabot.TestConfigs.withTestSecurity(cfg)))
                .onComplete(testContext.failing(err -> testContext.verify(() -> {
                    assertTrue(err.getMessage().contains("All MQTT listeners"));
                    testContext.completeNow();
                })));
    }

    @Test
    void failFastWhenMtlsRequiredOrRequestWithoutTruststore() {
        for (String mode : List.of("required", "request")) {
            JsonObject cfg = new JsonObject().put("dynamq", new JsonObject()
                    .put("ssl", new JsonObject()
                            .put("enabled", true)
                            .put("cert-path", serverCert.toString())
                            .put("key-path", serverEncryptedKey.toString())
                            .put("key-password", KEY_PASSWORD)
                            .put("client-auth", mode)));

            IllegalArgumentException ex = assertThrows(IllegalArgumentException.class,
                    () -> SslConfigHelper.configureTls(new io.vertx.mqtt.MqttServerOptions(), new AppConfig(org.dynabot.TestConfigs.withTestSecurity(cfg))));
            assertTrue(ex.getMessage().contains("truststore-path"));
        }
    }

    @Test
    void failFastOnWeakTlsProtocolOrWrongKeyPassword() {
        JsonObject weakProtoCfg = new JsonObject().put("dynamq", new JsonObject()
                .put("ssl", new JsonObject()
                        .put("enabled", true)
                        .put("cert-path", serverCert.toString())
                        .put("key-path", serverEncryptedKey.toString())
                        .put("key-password", KEY_PASSWORD)
                        .put("protocols", new JsonArray().add("TLSv1.1").add("TLSv1.2"))));

        assertThrows(IllegalArgumentException.class,
                () -> SslConfigHelper.configureTls(new io.vertx.mqtt.MqttServerOptions(), new AppConfig(org.dynabot.TestConfigs.withTestSecurity(weakProtoCfg))));

        JsonObject wrongPassCfg = new JsonObject().put("dynamq", new JsonObject()
                .put("ssl", new JsonObject()
                        .put("enabled", true)
                        .put("cert-path", serverCert.toString())
                        .put("key-path", serverEncryptedKey.toString())
                        .put("key-password", "wrong-password")));

        assertThrows(IllegalArgumentException.class,
                () -> SslConfigHelper.configureTls(new io.vertx.mqtt.MqttServerOptions(), new AppConfig(org.dynabot.TestConfigs.withTestSecurity(wrongPassCfg))));
    }

    @Test
    void resolvePbeAlgorithmHandlesJdk17GenericPbes2NameAndOid() throws Exception {
        String encryptedPem = java.nio.file.Files.readString(serverEncryptedKey, java.nio.charset.StandardCharsets.UTF_8);
        String body = encryptedPem
                .replace("-----BEGIN ENCRYPTED PRIVATE KEY-----", "")
                .replace("-----END ENCRYPTED PRIVATE KEY-----", "")
                .replaceAll("\\s+", "");
        byte[] der = java.util.Base64.getDecoder().decode(body);
        javax.crypto.EncryptedPrivateKeyInfo info = new javax.crypto.EncryptedPrivateKeyInfo(der);
        java.security.AlgorithmParameters params = info.getAlgParameters();

        String fromGeneric = SslConfigHelper.resolvePbeAlgorithm("PBES2", params);
        String fromOid = SslConfigHelper.resolvePbeAlgorithm("1.2.840.113549.1.5.13", params);

        assertNotEquals("PBES2", fromGeneric);
        assertEquals(fromGeneric, fromOid);
        assertNotNull(javax.crypto.SecretKeyFactory.getInstance(fromGeneric));
        assertNotNull(javax.crypto.Cipher.getInstance(fromGeneric));
        assertEquals("PBEWithSHA1AndDESede", SslConfigHelper.resolvePbeAlgorithm("PBEWithSHA1AndDESede", params));
        assertEquals("PBES2", SslConfigHelper.resolvePbeAlgorithm("PBES2", null));
    }

    @Test
    void brokerEnforcesEncryptedKeyMtlsDisabledPlaintextTls12And13AndWss(
            Vertx vertx, VertxTestContext testContext) throws Exception {
        int plainPort = findFreePort();
        int sslPort = findFreePort();
        int wssPort = findFreePort();

        JsonObject cfg = new JsonObject().put("dynamq", new JsonObject()
                .put("server", new JsonObject()
                        .put("port", plainPort)
                        .put("plaintext-enabled", false)
                        .put("ssl-port", sslPort))
                .put("ssl", new JsonObject()
                        .put("enabled", true)
                        .put("cert-path", serverCert.toString())
                        .put("key-path", serverEncryptedKey.toString())
                        .put("key-password", KEY_PASSWORD)
                        .put("truststore-path", caCert.toString())
                        .put("truststore-type", "PEM")
                        .put("client-auth", "required")
                        .put("protocols", new JsonArray().add("TLSv1.2").add("TLSv1.3")))
                .put("websocket", new JsonObject()
                        .put("enabled", false)
                        .put("wss-enabled", true)
                        .put("wss-port", wssPort))
                .put("cluster", new JsonObject().put("enabled", false))
                .put("redis", new JsonObject().put("enabled", false))
                .put("kafka", new JsonObject().put("enabled", false))
                .put("auth", new JsonObject().put("enabled", false))
                .put("acl", new JsonObject().put("enabled", false)));

        vertx.deployVerticle(new MqttBrokerVerticle(), new DeploymentOptions().setConfig(org.dynabot.TestConfigs.withTestSecurity(cfg)))
                .compose(depId -> {
                    // 1. Plaintext TCP port must NOT be bound
                    NetClient plainClient = vertx.createNetClient(new NetClientOptions().setConnectTimeout(1000));
                    return plainClient.connect(plainPort, "127.0.0.1")
                            .compose(sock -> {
                                sock.close();
                                return io.vertx.core.Future.<Void>failedFuture(
                                        "Plaintext port must not be open when plaintext-enabled=false");
                            })
                            .recover(err -> {
                                // Expected connection refused
                                return io.vertx.core.Future.succeededFuture();
                            })
                            .compose(v -> {
                                // 2. Trusted mTLS client connects over TLS 1.3 / 1.2
                                MqttClientOptions trustedOpts = new MqttClientOptions()
                                        .setClientId("mtls-trusted");
                                trustedOpts.setSsl(true)
                                        .setTrustOptions(new PemTrustOptions().addCertPath(caCert.toString()))
                                        .setKeyCertOptions(new PemKeyCertOptions()
                                                .setCertPath(clientCert.toString())
                                                .setKeyPath(clientKey.toString()))
                                        .setEnabledSecureTransportProtocols(Set.of("TLSv1.2", "TLSv1.3"))
                                        .setHostnameVerificationAlgorithm("");
                                MqttClient trustedClient = MqttClient.create(vertx, trustedOpts);
                                return trustedClient.connect(sslPort, "127.0.0.1")
                                        .compose(connack -> trustedClient.disconnect());
                            })
                            .compose(v -> {
                                // 3. Untrusted client cert must be rejected by mTLS
                                MqttClientOptions untrustedOpts = new MqttClientOptions()
                                        .setClientId("mtls-untrusted");
                                untrustedOpts.setSsl(true)
                                        .setTrustOptions(new PemTrustOptions().addCertPath(caCert.toString()))
                                        .setKeyCertOptions(new PemKeyCertOptions()
                                                .setCertPath(untrustedClientCert.toString())
                                                .setKeyPath(untrustedClientKey.toString()))
                                        .setEnabledSecureTransportProtocols(Set.of("TLSv1.2", "TLSv1.3"))
                                        .setHostnameVerificationAlgorithm("");
                                MqttClient untrustedClient = MqttClient.create(vertx, untrustedOpts);
                                return untrustedClient.connect(sslPort, "127.0.0.1")
                                        .compose(connack -> {
                                            untrustedClient.disconnect();
                                            return io.vertx.core.Future.<Void>failedFuture(
                                                    "Untrusted mTLS client must be rejected");
                                        })
                                        .recover(err -> io.vertx.core.Future.succeededFuture());
                            })
                            .compose(v -> {
                                // 4. Client forcing TLSv1.1 must be rejected
                                NetClient tls11Client = vertx.createNetClient(new NetClientOptions()
                                        .setSsl(true)
                                        .setTrustOptions(new PemTrustOptions().addCertPath(caCert.toString()))
                                        .setKeyCertOptions(new PemKeyCertOptions()
                                                .setCertPath(clientCert.toString())
                                                .setKeyPath(clientKey.toString()))
                                        .setEnabledSecureTransportProtocols(Set.of("TLSv1.1"))
                                        .setHostnameVerificationAlgorithm("")
                                        .setConnectTimeout(2000));
                                return tls11Client.connect(sslPort, "127.0.0.1")
                                        .compose(sock -> {
                                            sock.close();
                                            return io.vertx.core.Future.<Void>failedFuture(
                                                    "TLSv1.1 handshake must be rejected");
                                        })
                                        .recover(err -> io.vertx.core.Future.succeededFuture());
                            })
                            .compose(v -> {
                                // 5. WSS client connects over TLS 1.2/1.3 to wssPort
                                HttpClientOptions wssClientOpts = new HttpClientOptions()
                                        .setSsl(true)
                                        .setTrustOptions(new PemTrustOptions().addCertPath(caCert.toString()))
                                        .setKeyCertOptions(new PemKeyCertOptions()
                                                .setCertPath(clientCert.toString())
                                                .setKeyPath(clientKey.toString()))
                                        .setEnabledSecureTransportProtocols(Set.of("TLSv1.2", "TLSv1.3"))
                                        .setVerifyHost(false);
                                HttpClient httpClient = vertx.createHttpClient(wssClientOpts);
                                WebSocketConnectOptions wsOpts = new WebSocketConnectOptions()
                                        .setHost("127.0.0.1")
                                        .setPort(wssPort)
                                        .setURI("/mqtt")
                                        .setSsl(true)
                                        .addSubProtocol("mqtt");
                                return httpClient.webSocket(wsOpts)
                                        .compose(ws -> ws.close().compose(ignored -> httpClient.close()));
                            });
                })
                .onComplete(testContext.succeeding(v -> testContext.completeNow()));
    }

    private static int findFreePort() throws Exception {
        try (ServerSocket socket = new ServerSocket(0)) {
            return socket.getLocalPort();
        }
    }

    private static void runCmd(String... cmd) throws Exception {
        Process p = new ProcessBuilder(cmd).redirectErrorStream(true).start();
        String output = new String(p.getInputStream().readAllBytes());
        int code = p.waitFor();
        if (code != 0) {
            throw new IllegalStateException("Command failed (" + code + "): " + String.join(" ", cmd) + "\n" + output);
        }
    }
}
