package org.dynabot.mqtt;

import io.vertx.core.DeploymentOptions;
import io.vertx.core.Future;
import io.vertx.core.Vertx;
import io.vertx.core.http.HttpClient;
import io.vertx.core.http.HttpClientOptions;
import io.vertx.core.http.HttpMethod;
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
import org.dynabot.TestConfigs;
import org.dynabot.admin.AdminApiVerticle;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.io.TempDir;

import javax.net.ssl.SSLPeerUnverifiedException;
import java.io.IOException;
import java.net.ServerSocket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.cert.Certificate;
import java.security.cert.X509Certificate;
import java.util.List;
import java.util.Set;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

@ExtendWith(VertxExtension.class)
class TlsReloadTest {

    private static final String KEY_PASSWORD = "pbes2-reload-secret-password";
    private static final String OTHER_PASSWORD = "completely-different-password";
    private static final String JKS_PASSWORD = "jks-keystore-password";
    private static final String ADMIN_KEY = "tls-reload-admin-key-0123456789abcdef";
    private static final String VIEWER_KEY = "tls-reload-viewer-key-0123456789abcde";

    @TempDir
    static Path tempDir;

    static Path ca1Cert;
    static Path ca1Key;
    static Path ca2Cert;
    static Path ca2Key;
    static Path serverV1Cert;
    static Path serverV1EncryptedKey;
    static Path serverV2Cert;
    static Path serverV2EncryptedKey;
    static Path serverWrongPassEncryptedKey;
    static Path client1Cert;
    static Path client1Key;
    static Path client2Cert;
    static Path client2Key;
    static Path jksV1;
    static Path jksV2;

    @BeforeAll
    static void generateAllFixtures() throws Exception {
        ca1Cert = tempDir.resolve("ca1.crt");
        ca1Key = tempDir.resolve("ca1.key");
        ca2Cert = tempDir.resolve("ca2.crt");
        ca2Key = tempDir.resolve("ca2.key");

        // CA 1 & CA 2
        runCmd("openssl", "req", "-x509", "-newkey", "rsa:2048", "-nodes",
                "-keyout", ca1Key.toString(), "-out", ca1Cert.toString(),
                "-days", "1", "-subj", "/CN=DynaMQ-CA-1");
        runCmd("openssl", "req", "-x509", "-newkey", "rsa:2048", "-nodes",
                "-keyout", ca2Key.toString(), "-out", ca2Cert.toString(),
                "-days", "1", "-subj", "/CN=DynaMQ-CA-2");

        // Server V1 (signed by CA1, PBES2 encrypted PKCS#8 key)
        serverV1Cert = tempDir.resolve("server-v1.crt");
        serverV1EncryptedKey = tempDir.resolve("server-v1-enc.key");
        Path serverV1Plain = tempDir.resolve("server-v1-plain.key");
        generateSignedCertAndEncryptedKey("broker-v1", ca1Cert, ca1Key, serverV1Cert, serverV1Plain,
                serverV1EncryptedKey, KEY_PASSWORD);

        // Server V2 (signed by CA1, PBES2 encrypted PKCS#8 key)
        serverV2Cert = tempDir.resolve("server-v2.crt");
        serverV2EncryptedKey = tempDir.resolve("server-v2-enc.key");
        Path serverV2Plain = tempDir.resolve("server-v2-plain.key");
        generateSignedCertAndEncryptedKey("broker-v2", ca1Cert, ca1Key, serverV2Cert, serverV2Plain,
                serverV2EncryptedKey, KEY_PASSWORD);

        // Server key encrypted with wrong password
        serverWrongPassEncryptedKey = tempDir.resolve("server-wrong-pass.key");
        runCmd("openssl", "pkcs8", "-topk8", "-v2", "aes-256-cbc",
                "-in", serverV2Plain.toString(), "-out", serverWrongPassEncryptedKey.toString(),
                "-passout", "pass:" + OTHER_PASSWORD);

        // Client 1 (signed by CA1) and Client 2 (signed by CA2)
        client1Cert = tempDir.resolve("client1.crt");
        client1Key = tempDir.resolve("client1.key");
        generateSignedClientCert("device-ca1", ca1Cert, ca1Key, client1Cert, client1Key);

        client2Cert = tempDir.resolve("client2.crt");
        client2Key = tempDir.resolve("client2.key");
        generateSignedClientCert("device-ca2", ca2Cert, ca2Key, client2Cert, client2Key);

        // JKS V1 (CN=jks-v1, signed by CA1) and JKS V2 (CN=jks-v2, signed by CA1)
        jksV1 = tempDir.resolve("broker-v1.jks");
        jksV2 = tempDir.resolve("broker-v2.jks");
        generateJksFromPem(serverV1Cert, serverV1Plain, ca1Cert, jksV1, JKS_PASSWORD);
        generateJksFromPem(serverV2Cert, serverV2Plain, ca1Cert, jksV2, JKS_PASSWORD);
    }

    @Test
    void manualReloadRotatesEncryptedPemOnTlsAndWssPreservesSessionsEnforcesRbacAndRollsBackInvalidBundle(
            Vertx vertx, VertxTestContext testContext) throws Exception {
        Path workDir = Files.createTempDirectory(tempDir, "pem-reload-");
        Path activeCert = workDir.resolve("active.crt");
        Path activeKey = workDir.resolve("active.key");
        Files.copy(serverV1Cert, activeCert, StandardCopyOption.REPLACE_EXISTING);
        Files.copy(serverV1EncryptedKey, activeKey, StandardCopyOption.REPLACE_EXISTING);

        int sslPort = findFreePort();
        int wssPort = findFreePort();
        int adminPort = findFreePort();

        JsonObject cfg = TestConfigs.withTestSecurity(new JsonObject().put("dynamq", new JsonObject()
                .put("server", new JsonObject()
                        .put("plaintext-enabled", false)
                        .put("ssl-port", sslPort))
                .put("ssl", new JsonObject()
                        .put("enabled", true)
                        .put("cert-path", activeCert.toString())
                        .put("key-path", activeKey.toString())
                        .put("key-password", KEY_PASSWORD)
                        .put("protocols", new JsonArray().add("TLSv1.2").add("TLSv1.3"))
                        .put("reload", new JsonObject().put("enabled", false)))
                .put("websocket", new JsonObject()
                        .put("enabled", false)
                        .put("wss-enabled", true)
                        .put("wss-port", wssPort))
                .put("admin", new JsonObject()
                        .put("port", adminPort)
                        .put("auth", new JsonObject()
                                .put("enabled", true)
                                .put("keys", new JsonArray()
                                        .add(new JsonObject().put("name", "ops-admin").put("key", ADMIN_KEY).put("role", "ADMIN"))
                                        .add(new JsonObject().put("name", "ops-viewer").put("key", VIEWER_KEY).put("role", "VIEWER")))))
                .put("cluster", new JsonObject().put("enabled", false))
                .put("redis", new JsonObject().put("enabled", false))
                .put("kafka", new JsonObject().put("enabled", false))
                .put("auth", new JsonObject().put("enabled", false))
                .put("acl", new JsonObject().put("enabled", false))));

        HttpClient httpClient = vertx.createHttpClient();
        MqttClient persistentClient = MqttClient.create(vertx, buildTlsMqttClientOptions("persistent-client", ca1Cert, null, null));

        vertx.deployVerticle(MqttBrokerVerticle::new, new DeploymentOptions().setInstances(2).setConfig(cfg))
                .compose(brokerDep -> vertx.deployVerticle(new AdminApiVerticle(), new DeploymentOptions().setConfig(cfg))
                        .compose(adminDep -> {
                            // 1. Connect persistent MQTT session over TLS and verify initial cert CN=broker-v1 on TLS & WSS
                            return persistentClient.connect(sslPort, "127.0.0.1")
                                    .compose(connack -> fetchServerCertSubjectOverTls(vertx, sslPort, ca1Cert))
                                    .compose(subject -> {
                                        testContext.verify(() -> assertTrue(subject.contains("CN=broker-v1"),
                                                "Expected initial TLS cert CN=broker-v1 but got " + subject));
                                        return fetchServerCertSubjectOverWss(vertx, wssPort, ca1Cert);
                                    })
                                    .compose(wssSubject -> {
                                        testContext.verify(() -> assertTrue(wssSubject.contains("CN=broker-v1"),
                                                "Expected initial WSS cert CN=broker-v1 but got " + wssSubject));
                                        // 2. Replace cert & PBES2 encrypted key atomically on disk with V2
                                        try {
                                            atomicReplace(serverV2Cert, activeCert);
                                            atomicReplace(serverV2EncryptedKey, activeKey);
                                        } catch (IOException e) {
                                            return Future.failedFuture(e);
                                        }
                                        // 3. VIEWER key must receive 403 Forbidden
                                        return postReload(httpClient, adminPort, VIEWER_KEY);
                                    })
                                    .compose(viewerResp -> {
                                        testContext.verify(() -> assertEquals(403, viewerResp.statusCode));
                                        // 4. ADMIN key triggers reload -> 200 OK
                                        return postReload(httpClient, adminPort, ADMIN_KEY);
                                    })
                                    .compose(adminResp -> {
                                        testContext.verify(() -> {
                                            assertEquals(200, adminResp.statusCode);
                                            JsonObject body = new JsonObject(adminResp.body);
                                            assertTrue(body.getBoolean("success"));
                                            assertEquals(1L, body.getLong("reloadCount"));
                                            assertTrue(body.getString("certificateSubject").contains("CN=broker-v2"));
                                            assertFalse(adminResp.body.contains(KEY_PASSWORD),
                                                    "Reload response must never leak key password");
                                            assertFalse(adminResp.body.contains("PRIVATE KEY"),
                                                    "Reload response must never leak private key material");
                                            assertTrue(persistentClient.isConnected(),
                                                    "Existing MQTT session must stay connected across TLS reload");
                                        });
                                        // 5. Verify new TLS and WSS connections present CN=broker-v2
                                        return fetchServerCertSubjectOverTls(vertx, sslPort, ca1Cert);
                                    })
                                    .compose(newTlsSubject -> {
                                        testContext.verify(() -> assertTrue(newTlsSubject.contains("CN=broker-v2"),
                                                "Expected rotated TLS cert CN=broker-v2 but got " + newTlsSubject));
                                        return fetchServerCertSubjectOverWss(vertx, wssPort, ca1Cert);
                                    })
                                    .compose(newWssSubject -> {
                                        testContext.verify(() -> assertTrue(newWssSubject.contains("CN=broker-v2"),
                                                "Expected rotated WSS cert CN=broker-v2 but got " + newWssSubject));
                                        // 6. Corrupt certificate -> reload must fail with 400 and keep CN=broker-v2 active
                                        try {
                                            Files.writeString(activeCert, "NOT-A-VALID-CERT", StandardCharsets.UTF_8);
                                        } catch (IOException e) {
                                            return Future.failedFuture(e);
                                        }
                                        return postReload(httpClient, adminPort, ADMIN_KEY);
                                    })
                                    .compose(corruptResp -> {
                                        testContext.verify(() -> {
                                            assertEquals(400, corruptResp.statusCode);
                                            assertFalse(corruptResp.body.contains(KEY_PASSWORD));
                                        });
                                        return fetchServerCertSubjectOverTls(vertx, sslPort, ca1Cert);
                                    })
                                    .compose(stillValidSubject -> {
                                        testContext.verify(() -> assertTrue(stillValidSubject.contains("CN=broker-v2"),
                                                "Previous valid cert must stay active after failed reload"));
                                        // 7. Wrong key password -> reload must fail with 400 and keep CN=broker-v2 active
                                        try {
                                            atomicReplace(serverV2Cert, activeCert);
                                            atomicReplace(serverWrongPassEncryptedKey, activeKey);
                                        } catch (IOException e) {
                                            return Future.failedFuture(e);
                                        }
                                        return postReload(httpClient, adminPort, ADMIN_KEY);
                                    })
                                    .compose(wrongPassResp -> {
                                        testContext.verify(() -> {
                                            assertEquals(400, wrongPassResp.statusCode);
                                            assertFalse(wrongPassResp.body.contains(KEY_PASSWORD));
                                        });
                                        return fetchServerCertSubjectOverTls(vertx, sslPort, ca1Cert);
                                    })
                                    .compose(stillValidSubject2 -> {
                                        testContext.verify(() -> assertTrue(stillValidSubject2.contains("CN=broker-v2")));
                                        // 8. Verify audit log recorded reload attempts
                                        return httpClient.request(HttpMethod.GET, adminPort, "127.0.0.1", "/api/admin/audit?limit=10")
                                                .compose(req -> req.putHeader("X-API-Key", ADMIN_KEY).send())
                                                .compose(resp -> resp.body().map(b -> new HttpResp(resp.statusCode(), b.toString())));
                                    })
                                    .compose(auditResp -> {
                                        testContext.verify(() -> {
                                            assertEquals(200, auditResp.statusCode);
                                            JsonArray entries = new JsonObject(auditResp.body).getJsonArray("entries");
                                            assertTrue(entries.size() >= 4);
                                            boolean sawDeniedViewer = false;
                                            boolean sawSuccessAdmin = false;
                                            for (int i = 0; i < entries.size(); i++) {
                                                JsonObject e = entries.getJsonObject(i);
                                                if ("tls/reload".equals(e.getString("resource"))) {
                                                    if ("DENIED".equals(e.getString("outcome")) && "VIEWER".equals(e.getString("role"))) {
                                                        sawDeniedViewer = true;
                                                    }
                                                    if ("SUCCESS".equals(e.getString("outcome")) && "ADMIN".equals(e.getString("role"))) {
                                                        sawSuccessAdmin = true;
                                                    }
                                                }
                                            }
                                            assertTrue(sawDeniedViewer, "Audit log must record denied VIEWER reload attempt");
                                            assertTrue(sawSuccessAdmin, "Audit log must record successful ADMIN reload");
                                        });
                                        return persistentClient.disconnect()
                                                .recover(err -> Future.succeededFuture())
                                                .compose(v -> vertx.undeploy(adminDep))
                                                .compose(v -> vertx.undeploy(brokerDep));
                                    });
                        }))
                .onComplete(testContext.succeedingThenComplete());

        assertTrue(testContext.awaitCompletion(20, TimeUnit.SECONDS));
    }

    @Test
    void reloadRotatesJksKeystoreAndMtlsCaTruststore(Vertx vertx, VertxTestContext testContext) throws Exception {
        Path workDir = Files.createTempDirectory(tempDir, "jks-mtls-reload-");
        Path activeJks = workDir.resolve("active.jks");
        Path activeCa = workDir.resolve("active-ca.crt");
        Files.copy(jksV1, activeJks, StandardCopyOption.REPLACE_EXISTING);
        Files.copy(ca1Cert, activeCa, StandardCopyOption.REPLACE_EXISTING);

        int sslPort = findFreePort();

        JsonObject cfg = TestConfigs.withTestSecurity(new JsonObject().put("dynamq", new JsonObject()
                .put("server", new JsonObject()
                        .put("plaintext-enabled", false)
                        .put("ssl-port", sslPort))
                .put("ssl", new JsonObject()
                        .put("enabled", true)
                        .put("keystore-path", activeJks.toString())
                        .put("keystore-type", "JKS")
                        .put("key-password", JKS_PASSWORD)
                        .put("truststore-path", activeCa.toString())
                        .put("truststore-type", "PEM")
                        .put("client-auth", "required")
                        .put("protocols", new JsonArray().add("TLSv1.2").add("TLSv1.3"))
                        .put("reload", new JsonObject().put("enabled", false)))
                .put("websocket", new JsonObject().put("enabled", false).put("wss-enabled", false))
                .put("cluster", new JsonObject().put("enabled", false))
                .put("redis", new JsonObject().put("enabled", false))
                .put("kafka", new JsonObject().put("enabled", false))
                .put("auth", new JsonObject().put("enabled", false))
                .put("acl", new JsonObject().put("enabled", false))));

        vertx.deployVerticle(new MqttBrokerVerticle(), new DeploymentOptions().setConfig(cfg))
                .compose(depId -> {
                    // 1. Client 1 (signed by CA1) connects; Client 2 (signed by CA2) is rejected
                    MqttClient c1 = MqttClient.create(vertx, buildTlsMqttClientOptions("c1", ca1Cert, client1Cert, client1Key));
                    return c1.connect(sslPort, "127.0.0.1")
                            .compose(v -> c1.disconnect())
                            .compose(v -> {
                                MqttClient c2Before = MqttClient.create(vertx, buildTlsMqttClientOptions("c2-before", ca1Cert, client2Cert, client2Key));
                                return c2Before.connect(sslPort, "127.0.0.1")
                                        .compose(ok -> {
                                            c2Before.disconnect();
                                            return Future.<Void>failedFuture("Client 2 must be rejected before CA truststore reload");
                                        })
                                        .recover(err -> Future.succeededFuture());
                            })
                            .compose(v -> {
                                // 2. Swap JKS keystore to V2 and CA truststore to CA2, then reload
                                try {
                                    atomicReplace(jksV2, activeJks);
                                    atomicReplace(ca2Cert, activeCa);
                                } catch (IOException e) {
                                    return Future.failedFuture(e);
                                }
                                ReloadableTlsManager manager = ReloadableTlsManager.getExisting(vertx);
                                assertNotNull(manager);
                                return manager.reload();
                            })
                            .compose(reloadResult -> {
                                testContext.verify(() -> assertTrue(reloadResult.certificateSubject().contains("CN=broker-v2")));
                                // 3. Client 2 (signed by CA2) now succeeds!
                                MqttClient c2After = MqttClient.create(vertx, buildTlsMqttClientOptions("c2-after", ca1Cert, client2Cert, client2Key));
                                return c2After.connect(sslPort, "127.0.0.1")
                                        .compose(ok -> c2After.disconnect());
                            })
                            .compose(v -> {
                                // 4. Client 1 (signed by CA1) is now rejected!
                                MqttClient c1After = MqttClient.create(vertx, buildTlsMqttClientOptions("c1-after", ca1Cert, client1Cert, client1Key));
                                return c1After.connect(sslPort, "127.0.0.1")
                                        .compose(ok -> {
                                            c1After.disconnect();
                                            return Future.<Void>failedFuture("Client 1 must be rejected after CA truststore swap to CA2");
                                        })
                                        .recover(err -> Future.succeededFuture());
                            })
                            .compose(v -> vertx.undeploy(depId));
                })
                .onComplete(testContext.succeedingThenComplete());

        assertTrue(testContext.awaitCompletion(20, TimeUnit.SECONDS));
    }

    @Test
    void automaticPollingDetectsFileChangeWithDebounceAndReloads(Vertx vertx, VertxTestContext testContext) throws Exception {
        Path workDir = Files.createTempDirectory(tempDir, "auto-poll-");
        Path activeCert = workDir.resolve("poll.crt");
        Path activeKey = workDir.resolve("poll.key");
        Files.copy(serverV1Cert, activeCert, StandardCopyOption.REPLACE_EXISTING);
        Files.copy(serverV1EncryptedKey, activeKey, StandardCopyOption.REPLACE_EXISTING);

        int sslPort = findFreePort();

        JsonObject cfg = TestConfigs.withTestSecurity(new JsonObject().put("dynamq", new JsonObject()
                .put("server", new JsonObject()
                        .put("plaintext-enabled", false)
                        .put("ssl-port", sslPort))
                .put("ssl", new JsonObject()
                        .put("enabled", true)
                        .put("cert-path", activeCert.toString())
                        .put("key-path", activeKey.toString())
                        .put("key-password", KEY_PASSWORD)
                        .put("protocols", new JsonArray().add("TLSv1.2").add("TLSv1.3"))
                        .put("reload", new JsonObject()
                                .put("enabled", true)
                                .put("poll-interval-ms", 100L)
                                .put("debounce-ms", 150L)))
                .put("websocket", new JsonObject().put("enabled", false).put("wss-enabled", false))
                .put("cluster", new JsonObject().put("enabled", false))
                .put("redis", new JsonObject().put("enabled", false))
                .put("kafka", new JsonObject().put("enabled", false))
                .put("auth", new JsonObject().put("enabled", false))
                .put("acl", new JsonObject().put("enabled", false))));

        vertx.deployVerticle(new MqttBrokerVerticle(), new DeploymentOptions().setConfig(cfg))
                .compose(depId -> fetchServerCertSubjectOverTls(vertx, sslPort, ca1Cert)
                        .compose(initialSubject -> {
                            testContext.verify(() -> assertTrue(initialSubject.contains("CN=broker-v1")));
                            try {
                                atomicReplace(serverV2Cert, activeCert);
                                atomicReplace(serverV2EncryptedKey, activeKey);
                            } catch (IOException e) {
                                return Future.failedFuture(e);
                            }
                            return waitForRotatedSubject(vertx, sslPort, ca1Cert, "CN=broker-v2", 25);
                        })
                        .compose(rotatedSubject -> {
                            testContext.verify(() -> assertTrue(rotatedSubject.contains("CN=broker-v2")));
                            return vertx.undeploy(depId);
                        }))
                .onComplete(testContext.succeedingThenComplete());

        assertTrue(testContext.awaitCompletion(15, TimeUnit.SECONDS));
    }

    private static Future<String> waitForRotatedSubject(Vertx vertx, int sslPort, Path trustCert,
            String expectedSubstring, int attemptsLeft) {
        return fetchServerCertSubjectOverTls(vertx, sslPort, trustCert).compose(subject -> {
            if (subject.contains(expectedSubstring)) {
                return Future.succeededFuture(subject);
            }
            if (attemptsLeft <= 1) {
                return Future.failedFuture("Timed out waiting for certificate rotation; last subject=" + subject);
            }
            io.vertx.core.Promise<String> next = io.vertx.core.Promise.promise();
            vertx.setTimer(150, id -> waitForRotatedSubject(vertx, sslPort, trustCert, expectedSubstring, attemptsLeft - 1)
                    .onComplete(next));
            return next.future();
        });
    }

    private static Future<String> fetchServerCertSubjectOverTls(Vertx vertx, int port, Path trustCa) {
        NetClient client = vertx.createNetClient(new NetClientOptions()
                .setSsl(true)
                .setTrustOptions(new PemTrustOptions().addCertPath(trustCa.toString()))
                .setEnabledSecureTransportProtocols(Set.of("TLSv1.2", "TLSv1.3"))
                .setHostnameVerificationAlgorithm(""));
        return client.connect(port, "127.0.0.1")
                .compose(socket -> {
                    try {
                        List<Certificate> certs = socket.peerCertificates();
                        String subject = ((X509Certificate) certs.get(0)).getSubjectX500Principal().getName();
                        return socket.close().compose(v -> client.close()).map(subject);
                    } catch (SSLPeerUnverifiedException e) {
                        return socket.close().compose(v -> client.close()).compose(v -> Future.failedFuture(e));
                    }
                });
    }

    private static Future<String> fetchServerCertSubjectOverWss(Vertx vertx, int port, Path trustCa) {
        HttpClient client = vertx.createHttpClient(new HttpClientOptions()
                .setSsl(true)
                .setTrustOptions(new PemTrustOptions().addCertPath(trustCa.toString()))
                .setEnabledSecureTransportProtocols(Set.of("TLSv1.2", "TLSv1.3"))
                .setVerifyHost(false));
        WebSocketConnectOptions wsOpts = new WebSocketConnectOptions()
                .setHost("127.0.0.1")
                .setPort(port)
                .setURI("/mqtt")
                .setSsl(true)
                .addSubProtocol("mqtt");
        return client.webSocket(wsOpts)
                .compose(ws -> {
                    try {
                        List<Certificate> certs = ws.peerCertificates();
                        String subject = ((X509Certificate) certs.get(0)).getSubjectX500Principal().getName();
                        return ws.close().compose(v -> client.close()).map(subject);
                    } catch (SSLPeerUnverifiedException e) {
                        return ws.close().compose(v -> client.close()).compose(v -> Future.failedFuture(e));
                    }
                });
    }

    private static MqttClientOptions buildTlsMqttClientOptions(String clientId, Path trustCa, Path clientCert, Path clientKey) {
        MqttClientOptions opts = new MqttClientOptions().setClientId(clientId);
        opts.setSsl(true)
                .setTrustOptions(new PemTrustOptions().addCertPath(trustCa.toString()))
                .setEnabledSecureTransportProtocols(Set.of("TLSv1.2", "TLSv1.3"))
                .setHostnameVerificationAlgorithm("");
        if (clientCert != null && clientKey != null) {
            opts.setKeyCertOptions(new PemKeyCertOptions()
                    .setCertPath(clientCert.toString())
                    .setKeyPath(clientKey.toString()));
        }
        return opts;
    }

    private static Future<HttpResp> postReload(HttpClient client, int port, String apiKey) {
        return client.request(HttpMethod.POST, port, "127.0.0.1", "/api/admin/tls/reload")
                .compose(req -> req.putHeader("X-API-Key", apiKey).send())
                .compose(resp -> resp.body().map(b -> new HttpResp(resp.statusCode(), b.toString())));
    }

    private static void atomicReplace(Path source, Path target) throws IOException {
        Path tmp = target.resolveSibling(target.getFileName() + ".tmp");
        Files.copy(source, tmp, StandardCopyOption.REPLACE_EXISTING);
        Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
    }

    private static void generateSignedCertAndEncryptedKey(String cn, Path caCert, Path caKey,
            Path certOut, Path plainKeyOut, Path encKeyOut, String password) throws Exception {
        Path csr = tempDir.resolve(cn + ".csr");
        runCmd("openssl", "req", "-newkey", "rsa:2048", "-nodes",
                "-keyout", plainKeyOut.toString(), "-out", csr.toString(),
                "-subj", "/CN=" + cn);
        runCmd("openssl", "x509", "-req", "-in", csr.toString(),
                "-CA", caCert.toString(), "-CAkey", caKey.toString(), "-CAcreateserial",
                "-out", certOut.toString(), "-days", "1");
        runCmd("openssl", "pkcs8", "-topk8", "-v2", "aes-256-cbc",
                "-in", plainKeyOut.toString(), "-out", encKeyOut.toString(),
                "-passout", "pass:" + password);
    }

    private static void generateSignedClientCert(String cn, Path caCert, Path caKey,
            Path certOut, Path keyOut) throws Exception {
        Path csr = tempDir.resolve(cn + ".csr");
        runCmd("openssl", "req", "-newkey", "rsa:2048", "-nodes",
                "-keyout", keyOut.toString(), "-out", csr.toString(),
                "-subj", "/CN=" + cn);
        runCmd("openssl", "x509", "-req", "-in", csr.toString(),
                "-CA", caCert.toString(), "-CAkey", caKey.toString(), "-CAcreateserial",
                "-out", certOut.toString(), "-days", "1");
    }

    private static void generateJksFromPem(Path cert, Path key, Path caCert, Path jksOut, String password) throws Exception {
        Path p12 = tempDir.resolve(jksOut.getFileName().toString() + ".p12");
        runCmd("openssl", "pkcs12", "-export",
                "-in", cert.toString(), "-inkey", key.toString(), "-certfile", caCert.toString(),
                "-out", p12.toString(), "-name", "broker", "-passout", "pass:" + password);
        runCmd("keytool", "-importkeystore",
                "-srckeystore", p12.toString(), "-srcstoretype", "PKCS12", "-srcstorepass", password,
                "-destkeystore", jksOut.toString(), "-deststoretype", "JKS", "-deststorepass", password,
                "-noprompt");
    }

    private static void runCmd(String... cmd) throws Exception {
        Process p = new ProcessBuilder(cmd).redirectErrorStream(true).start();
        String output = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        int code = p.waitFor();
        if (code != 0) {
            throw new IllegalStateException("Command failed (" + code + "): " + String.join(" ", cmd) + "\n" + output);
        }
    }

    private static int findFreePort() throws Exception {
        try (ServerSocket socket = new ServerSocket(0)) {
            return socket.getLocalPort();
        }
    }

    private record HttpResp(int statusCode, String body) {
    }
}
