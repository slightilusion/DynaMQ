package org.dynabot.mqtt;

import io.vertx.core.buffer.Buffer;
import io.vertx.core.http.ClientAuth;
import io.vertx.core.net.JksOptions;
import io.vertx.core.net.PemKeyCertOptions;
import io.vertx.core.net.PemTrustOptions;
import io.vertx.core.net.PfxOptions;
import io.vertx.mqtt.MqttServerOptions;
import lombok.extern.slf4j.Slf4j;
import org.dynabot.config.AppConfig;

import javax.crypto.Cipher;
import javax.crypto.EncryptedPrivateKeyInfo;
import javax.crypto.SecretKey;
import javax.crypto.SecretKeyFactory;
import javax.crypto.spec.PBEKeySpec;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.AlgorithmParameters;
import java.security.spec.PKCS8EncodedKeySpec;
import java.util.Base64;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * Configures and validates TLS, mTLS, encrypted private keys/keystores, and allowed protocols
 * for MQTT over TLS and MQTT over WSS listeners.
 */
@Slf4j
public final class SslConfigHelper {

    public static final Set<String> ALLOWED_TLS_PROTOCOLS = Set.of("TLSv1.2", "TLSv1.3");
    private static final String BEGIN_ENCRYPTED_PRIVATE_KEY = "-----BEGIN ENCRYPTED PRIVATE KEY-----";
    private static final String END_ENCRYPTED_PRIVATE_KEY = "-----END ENCRYPTED PRIVATE KEY-----";
    private static final String PBES2_ALG = "PBES2";
    private static final String PBES2_OID = "1.2.840.113549.1.5.13";

    private SslConfigHelper() {
    }

    /**
     * Validate and apply TLS/mTLS configuration from AppConfig onto the given MqttServerOptions.
     */
    public static MqttServerOptions configureTls(MqttServerOptions options, AppConfig config) {
        options.setSsl(true);

        // 1. Validate and apply TLS protocols (strictly TLS 1.2 / TLS 1.3)
        Set<String> protocols = validateProtocols(config.getSslProtocols());
        options.setEnabledSecureTransportProtocols(protocols);

        // 2. Configure server key/certificate (keystore or PEM, supporting encrypted keys)
        configureKeyCert(options, config);

        // 3. Configure mTLS client authentication and CA truststore
        ClientAuth clientAuth = parseClientAuth(config.getSslClientAuth());
        options.setClientAuth(clientAuth);
        configureTrustOptions(options, config, clientAuth);

        return options;
    }

    /**
     * Validate configured TLS protocols; only TLSv1.2 and TLSv1.3 are permitted.
     */
    public static Set<String> validateProtocols(List<String> configuredProtocols) {
        if (configuredProtocols == null || configuredProtocols.isEmpty()) {
            throw new IllegalArgumentException("At least one TLS protocol (TLSv1.2 or TLSv1.3) must be configured");
        }
        Set<String> validated = new LinkedHashSet<>();
        for (String protocol : configuredProtocols) {
            if (protocol == null || !ALLOWED_TLS_PROTOCOLS.contains(protocol)) {
                throw new IllegalArgumentException(
                        "Unsupported or insecure TLS protocol '" + protocol + "'. Only TLSv1.2 and TLSv1.3 are allowed.");
            }
            validated.add(protocol);
        }
        return validated;
    }

    public static ClientAuth parseClientAuth(String clientAuth) {
        if (clientAuth == null || clientAuth.isBlank() || "none".equalsIgnoreCase(clientAuth)) {
            return ClientAuth.NONE;
        }
        if ("required".equalsIgnoreCase(clientAuth)) {
            return ClientAuth.REQUIRED;
        }
        if ("request".equalsIgnoreCase(clientAuth)) {
            return ClientAuth.REQUEST;
        }
        throw new IllegalArgumentException(
                "Invalid dynamq.ssl.client-auth value: '" + clientAuth + "'. Expected none, request, or required.");
    }

    private static void configureKeyCert(MqttServerOptions options, AppConfig config) {
        String keystorePath = config.getSslKeystorePath();
        String keyPassword = config.getSslKeyPassword() != null ? config.getSslKeyPassword() : "";

        if (keystorePath != null && !keystorePath.isBlank()) {
            validateReadableFile(keystorePath, "SSL keystore");
            String type = resolveStoreType(config.getSslKeystoreType(), keystorePath, "PKCS12");
            if ("JKS".equals(type)) {
                options.setKeyCertOptions(new JksOptions()
                        .setPath(keystorePath)
                        .setPassword(keyPassword));
            } else {
                options.setKeyCertOptions(new PfxOptions()
                        .setPath(keystorePath)
                        .setPassword(keyPassword));
            }
            return;
        }

        String certPath = config.getSslCertPath();
        String keyPath = config.getSslKeyPath();
        if (keyPath != null && (keyPath.toLowerCase(Locale.ROOT).endsWith(".p12")
                || keyPath.toLowerCase(Locale.ROOT).endsWith(".pfx"))) {
            validateReadableFile(keyPath, "SSL PKCS12 keystore");
            options.setKeyCertOptions(new PfxOptions()
                    .setPath(keyPath)
                    .setPassword(keyPassword));
            return;
        }
        if (keyPath != null && keyPath.toLowerCase(Locale.ROOT).endsWith(".jks")) {
            validateReadableFile(keyPath, "SSL JKS keystore");
            options.setKeyCertOptions(new JksOptions()
                    .setPath(keyPath)
                    .setPassword(keyPassword));
            return;
        }

        validateReadableFile(certPath, "SSL certificate");
        validateReadableFile(keyPath, "SSL private key");

        try {
            String keyPem = Files.readString(Path.of(keyPath), StandardCharsets.UTF_8);
            if (keyPem.contains(BEGIN_ENCRYPTED_PRIVATE_KEY)) {
                if (keyPassword.isEmpty()) {
                    throw new IllegalArgumentException(
                            "SSL private key is encrypted but dynamq.ssl.key-password is empty");
                }
                String decryptedPem = decryptPkcs8Pem(keyPem, keyPassword);
                options.setKeyCertOptions(new PemKeyCertOptions()
                        .setCertPath(certPath)
                        .setKeyValue(Buffer.buffer(decryptedPem, "UTF-8")));
            } else {
                options.setKeyCertOptions(new PemKeyCertOptions()
                        .setCertPath(certPath)
                        .setKeyPath(keyPath));
            }
        } catch (IOException e) {
            throw new IllegalArgumentException("Failed to read SSL private key: " + keyPath, e);
        }
    }

    private static void configureTrustOptions(MqttServerOptions options, AppConfig config, ClientAuth clientAuth) {
        String truststorePath = config.getSslTruststorePath();
        String caCertPath = config.getSslCaCertPath();
        boolean hasTruststore = truststorePath != null && !truststorePath.isBlank();
        boolean hasCaCert = caCertPath != null && !caCertPath.isBlank();

        if ((clientAuth == ClientAuth.REQUIRED || clientAuth == ClientAuth.REQUEST)
                && !hasTruststore && !hasCaCert) {
            throw new IllegalArgumentException(
                    "mTLS client-auth='" + config.getSslClientAuth()
                            + "' requires a valid dynamq.ssl.truststore-path or dynamq.ssl.ca-cert-path");
        }

        if (hasTruststore) {
            validateReadableFile(truststorePath, "SSL truststore");
            String type = resolveStoreType(config.getSslTruststoreType(), truststorePath, "PEM");
            String trustPassword = config.getSslTruststorePassword() != null ? config.getSslTruststorePassword() : "";
            switch (type) {
                case "JKS" -> options.setTrustOptions(new JksOptions()
                        .setPath(truststorePath)
                        .setPassword(trustPassword));
                case "PKCS12" -> options.setTrustOptions(new PfxOptions()
                        .setPath(truststorePath)
                        .setPassword(trustPassword));
                case "PEM" -> options.setTrustOptions(new PemTrustOptions()
                        .addCertPath(truststorePath));
                default -> throw new IllegalArgumentException("Unsupported SSL truststore type: " + type);
            }
        } else if (hasCaCert) {
            validateReadableFile(caCertPath, "SSL CA certificate");
            options.setTrustOptions(new PemTrustOptions()
                    .addCertPath(caCertPath));
        }
    }

    private static String resolveStoreType(String configuredType, String path, String defaultType) {
        String lowerPath = path.toLowerCase(Locale.ROOT);
        if (lowerPath.endsWith(".jks")) {
            return "JKS";
        }
        if (lowerPath.endsWith(".p12") || lowerPath.endsWith(".pfx")) {
            return "PKCS12";
        }
        if (configuredType != null && !configuredType.isBlank()) {
            String upper = configuredType.trim().toUpperCase(Locale.ROOT);
            if ("P12".equals(upper) || "PFX".equals(upper)) {
                return "PKCS12";
            }
            return upper;
        }
        return defaultType;
    }

    private static void validateReadableFile(String filePath, String description) {
        if (filePath == null || filePath.isBlank()) {
            throw new IllegalArgumentException(description + " path must not be empty");
        }
        Path path = Path.of(filePath);
        if (!Files.isRegularFile(path) || !Files.isReadable(path)) {
            throw new IllegalArgumentException(description + " file does not exist or is not readable: " + filePath);
        }
    }

    /**
     * Decrypt a password-protected PKCS#8 PEM private key into an unencrypted PKCS#8 PEM string in memory.
     */
    static String decryptPkcs8Pem(String encryptedPem, String password) {
        try {
            int beginIdx = encryptedPem.indexOf(BEGIN_ENCRYPTED_PRIVATE_KEY);
            int endIdx = encryptedPem.indexOf(END_ENCRYPTED_PRIVATE_KEY);
            if (beginIdx < 0 || endIdx < 0 || endIdx <= beginIdx) {
                throw new IllegalArgumentException("Invalid encrypted PKCS#8 PEM format");
            }

            String base64Body = encryptedPem
                    .substring(beginIdx + BEGIN_ENCRYPTED_PRIVATE_KEY.length(), endIdx)
                    .replaceAll("\\s+", "");
            byte[] encryptedDer = Base64.getDecoder().decode(base64Body);

            EncryptedPrivateKeyInfo encryptedInfo = new EncryptedPrivateKeyInfo(encryptedDer);
            AlgorithmParameters algParams = encryptedInfo.getAlgParameters();
            String algName = resolvePbeAlgorithm(encryptedInfo.getAlgName(), algParams);

            PBEKeySpec keySpec = new PBEKeySpec(password.toCharArray());
            try {
                SecretKeyFactory keyFactory = SecretKeyFactory.getInstance(algName);
                SecretKey pbeKey = keyFactory.generateSecret(keySpec);

                Cipher cipher = Cipher.getInstance(algName);
                cipher.init(Cipher.DECRYPT_MODE, pbeKey, algParams);

                PKCS8EncodedKeySpec decryptedSpec = encryptedInfo.getKeySpec(cipher);
                String decryptedBase64 = Base64.getMimeEncoder(64, "\n".getBytes(StandardCharsets.US_ASCII))
                        .encodeToString(decryptedSpec.getEncoded());

                return "-----BEGIN PRIVATE KEY-----\n" + decryptedBase64 + "\n-----END PRIVATE KEY-----\n";
            } finally {
                keySpec.clearPassword();
            }
        } catch (IllegalArgumentException e) {
            throw e;
        } catch (Exception e) {
            throw new IllegalArgumentException(
                    "Failed to decrypt SSL private key (check dynamq.ssl.key-password): " + e.getMessage(), e);
        }
    }

    /**
     * Resolve the concrete JCA PBE algorithm name. On JDK 17 (prior to JDK-8231581),
     * {@link EncryptedPrivateKeyInfo#getAlgName()} returns {@code "PBES2"} (or its OID
     * {@code "1.2.840.113549.1.5.13"}), which is not a valid {@link SecretKeyFactory} algorithm;
     * the concrete algorithm (e.g. {@code PBEWithHmacSHA256AndAES_256}) is returned by
     * {@code algParams.toString()}.
     */
    static String resolvePbeAlgorithm(String algName, AlgorithmParameters algParams) {
        if (algParams != null && (PBES2_ALG.equalsIgnoreCase(algName) || PBES2_OID.equals(algName))) {
            String resolved = algParams.toString();
            if (resolved != null && !resolved.isBlank()) {
                return resolved;
            }
        }
        return algName;
    }
}
