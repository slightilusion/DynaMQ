package org.dynabot.mqtt;

import io.vertx.core.Future;
import io.vertx.core.Vertx;
import io.vertx.core.http.ClientAuth;
import io.vertx.core.net.KeyCertOptions;
import io.vertx.core.net.TrustOptions;
import io.vertx.mqtt.MqttServerOptions;
import lombok.extern.slf4j.Slf4j;
import org.dynabot.config.AppConfig;

import javax.net.ssl.KeyManager;
import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLEngine;
import javax.net.ssl.TrustManager;
import javax.net.ssl.TrustManagerFactory;
import javax.net.ssl.X509ExtendedKeyManager;
import javax.net.ssl.X509ExtendedTrustManager;
import javax.net.ssl.X509KeyManager;
import javax.net.ssl.X509TrustManager;
import java.io.IOException;
import java.io.InputStream;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.security.MessageDigest;
import java.security.Principal;
import java.security.PrivateKey;
import java.security.cert.CertificateEncodingException;
import java.security.cert.CertificateException;
import java.security.cert.X509Certificate;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Node-shared reloadable TLS credential manager for MQTT TLS and WSS listeners.
 * <p>
 * Delegates all file reading, protocol validation, mTLS truststore loading, and PKCS#8
 * encrypted key decryption to {@link SslConfigHelper}. Validates the full certificate,
 * private key, and truststore bundle off the Vert.x event loop before atomically swapping
 * the active {@link X509ExtendedKeyManager} and {@link X509ExtendedTrustManager} delegates.
 */
@Slf4j
public class ReloadableTlsManager {

    private static final ConcurrentHashMap<Vertx, ReloadableTlsManager> SHARED_INSTANCES = new ConcurrentHashMap<>();

    private final Vertx vertx;
    private final AppConfig config;
    private final ReloadableX509KeyManager delegatingKeyManager = new ReloadableX509KeyManager();
    private final ReloadableX509TrustManager delegatingTrustManager = new ReloadableX509TrustManager();

    private final Object reloadLock = new Object();
    private final AtomicBoolean initialized = new AtomicBoolean(false);
    private final AtomicBoolean hasTrustManager = new AtomicBoolean(false);
    private final AtomicBoolean pollInFlight = new AtomicBoolean(false);
    private final AtomicInteger listenerRefs = new AtomicInteger(0);
    private final AtomicLong reloadCount = new AtomicLong(0);

    private volatile Long pollTimerId;
    private volatile ReloadResult lastReloadResult;
    private volatile String activeMetaSignature;
    private volatile String activeFilesDigest;
    private volatile String pendingFilesDigest;
    private volatile long pendingDetectedAtMs;
    private volatile String lastFailedFilesDigest;

    public static ReloadableTlsManager getShared(Vertx vertx, AppConfig config) {
        return SHARED_INSTANCES.computeIfAbsent(vertx, v -> new ReloadableTlsManager(v, config));
    }

    public static ReloadableTlsManager getExisting(Vertx vertx) {
        return vertx != null ? SHARED_INSTANCES.get(vertx) : null;
    }

    public static void clearShared(Vertx vertx) {
        if (vertx == null) {
            return;
        }
        ReloadableTlsManager removed = SHARED_INSTANCES.remove(vertx);
        if (removed != null) {
            removed.stop();
        }
    }

    public ReloadableTlsManager(Vertx vertx, AppConfig config) {
        this.vertx = vertx;
        this.config = config;
    }

    /**
     * Register a verticle listener referencing this shared manager.
     */
    public void registerListener() {
        listenerRefs.incrementAndGet();
    }

    /**
     * Unregister a verticle listener; stops polling when no listeners remain.
     */
    public void unregisterListener() {
        int remaining = listenerRefs.decrementAndGet();
        if (remaining <= 0) {
            listenerRefs.set(0);
            stopPolling();
        }
    }

    /**
     * Ensure initial TLS credentials are loaded and validated off the event loop.
     */
    public Future<ReloadResult> ensureInitialized() {
        if (initialized.get()) {
            return Future.succeededFuture(lastReloadResult);
        }
        return vertx.executeBlocking(() -> {
            synchronized (reloadLock) {
                if (initialized.get()) {
                    return lastReloadResult;
                }
                ReloadResult result = loadAndSwapSync(false);
                initialized.set(true);
                return result;
            }
        });
    }

    /**
     * Apply the reloadable TLS delegates and strict TLS protocol/mTLS settings onto MqttServerOptions.
     * Must be called after {@link #ensureInitialized()} completes.
     */
    public MqttServerOptions configureServerOptions(MqttServerOptions options) {
        if (!initialized.get()) {
            throw new IllegalStateException("ReloadableTlsManager has not been initialized");
        }
        options.setSsl(true);

        // Enforce strict TLSv1.2 / TLSv1.3 protocols via SslConfigHelper
        Set<String> protocols = SslConfigHelper.validateProtocols(config.getSslProtocols());
        options.setEnabledSecureTransportProtocols(protocols);

        ClientAuth clientAuth = SslConfigHelper.parseClientAuth(config.getSslClientAuth());
        options.setClientAuth(clientAuth);

        options.setKeyCertOptions(KeyCertOptions.wrap(delegatingKeyManager));
        if (hasTrustManager.get()) {
            options.setTrustOptions(TrustOptions.wrap(delegatingTrustManager));
        }
        return options;
    }

    /**
     * Trigger a full validation and atomic reload of TLS credentials off the Vert.x event loop.
     * On failure, the previously active TLS credentials remain untouched.
     */
    public Future<ReloadResult> reload() {
        return vertx.executeBlocking(() -> {
            synchronized (reloadLock) {
                ReloadResult result = loadAndSwapSync(true);
                initialized.set(true);
                return result;
            }
        });
    }

    /**
     * Start periodic file-change polling if enabled in configuration.
     * Idempotent across multiple MqttBrokerVerticle instances.
     */
    public void startPolling() {
        if (!config.isSslReloadEnabled()) {
            return;
        }
        long intervalMs = config.getSslReloadPollIntervalMs();
        if (intervalMs <= 0) {
            return;
        }
        synchronized (reloadLock) {
            if (pollTimerId != null) {
                return;
            }
            pollTimerId = vertx.setPeriodic(intervalMs, id -> pollForChanges());
            log.info("TLS automatic certificate reload polling started (interval={}ms, debounce={}ms)",
                    intervalMs, config.getSslReloadDebounceMs());
        }
    }

    /**
     * Stop periodic polling timer.
     */
    public void stopPolling() {
        synchronized (reloadLock) {
            if (pollTimerId != null) {
                vertx.cancelTimer(pollTimerId);
                pollTimerId = null;
            }
        }
    }

    /**
     * Stop this manager and release polling timers.
     */
    public void stop() {
        stopPolling();
    }

    public ReloadResult getLastReloadResult() {
        return lastReloadResult;
    }

    public boolean isInitialized() {
        return initialized.get();
    }

    void pollForChanges() {
        if (!initialized.get() || !pollInFlight.compareAndSet(false, true)) {
            return;
        }
        vertx.executeBlocking(() -> {
            try {
                checkAndReloadIfChangedSync();
            } finally {
                pollInFlight.set(false);
            }
            return (Void) null;
        });
    }

    private void checkAndReloadIfChangedSync() {
        List<Path> watchedFiles = resolveWatchedFiles();
        if (watchedFiles.isEmpty()) {
            return;
        }

        String currentMeta = computeMetadataSignature(watchedFiles);
        if (currentMeta.equals(activeMetaSignature) && pendingFilesDigest == null) {
            return;
        }

        String currentDigest;
        try {
            currentDigest = computeFilesSha256(watchedFiles);
        } catch (IOException e) {
            log.warn("TLS reload poll skipped because a certificate file could not be read: {}",
                    sanitizeError(e.getMessage()));
            return;
        }

        if (currentDigest.equals(activeFilesDigest)) {
            activeMetaSignature = currentMeta;
            pendingFilesDigest = null;
            lastFailedFilesDigest = null;
            return;
        }

        if (currentDigest.equals(lastFailedFilesDigest)) {
            return;
        }

        long now = System.currentTimeMillis();
        long debounceMs = config.getSslReloadDebounceMs();

        if (debounceMs > 0) {
            if (!currentDigest.equals(pendingFilesDigest)) {
                pendingFilesDigest = currentDigest;
                pendingDetectedAtMs = now;
                return;
            }
            if (now - pendingDetectedAtMs < debounceMs) {
                return;
            }
        }

        synchronized (reloadLock) {
            try {
                ReloadResult result = loadAndSwapSync(true);
                log.info("Automatic TLS reload succeeded (reloadCount={}, subject={}, serial={})",
                        result.reloadCount(), result.certificateSubject(), result.certificateSerial());
            } catch (Exception e) {
                lastFailedFilesDigest = currentDigest;
                pendingFilesDigest = null;
                log.error("Automatic TLS reload failed; keeping previous valid TLS credentials active: {}",
                        sanitizeError(e.getMessage()));
            }
        }
    }

    private ReloadResult loadAndSwapSync(boolean isReload) {
        try {
            ValidatedBundle bundle = validateAndLoadBundleSync();

            // Atomic swap of credentials only after full validation succeeds
            delegatingKeyManager.setDelegate(bundle.keyManager);
            if (bundle.trustManager != null) {
                delegatingTrustManager.setDelegate(bundle.trustManager);
                hasTrustManager.set(true);
            } else {
                delegatingTrustManager.setDelegate(null);
                hasTrustManager.set(false);
            }

            long count = isReload ? reloadCount.incrementAndGet() : reloadCount.get();
            ReloadResult result = new ReloadResult(
                    Instant.now(),
                    count,
                    bundle.certificateSubject,
                    bundle.certificateSerial,
                    bundle.certificateNotAfter,
                    bundle.certificateFingerprint);

            this.lastReloadResult = result;
            this.activeMetaSignature = bundle.metaSignature;
            this.activeFilesDigest = bundle.filesDigest;
            this.pendingFilesDigest = null;
            this.lastFailedFilesDigest = null;
            return result;
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException(sanitizeError(e.getMessage()), e);
        } catch (Exception e) {
            throw new IllegalArgumentException("Failed to load TLS credentials: " + sanitizeError(e.getMessage()), e);
        }
    }

    private ValidatedBundle validateAndLoadBundleSync() throws Exception {
        // 1. Delegate protocol validation, file checks, mTLS checks, and PBES2 PKCS#8 decryption to SslConfigHelper
        MqttServerOptions tempOptions = new MqttServerOptions();
        SslConfigHelper.configureTls(tempOptions, config);

        // 2. Build and validate KeyManagerFactory
        KeyCertOptions keyCertOptions = tempOptions.getKeyCertOptions();
        if (keyCertOptions == null) {
            throw new IllegalArgumentException("TLS key/certificate options could not be constructed");
        }
        KeyManagerFactory kmf = keyCertOptions.getKeyManagerFactory(vertx);
        X509KeyManager x509KeyManager = extractX509KeyManager(kmf);
        if (x509KeyManager == null) {
            throw new IllegalArgumentException("No X509KeyManager produced by TLS key/certificate configuration");
        }

        // 3. Build and validate TrustManagerFactory if configured
        TrustOptions trustOptions = tempOptions.getTrustOptions();
        TrustManagerFactory tmf = null;
        X509TrustManager x509TrustManager = null;
        if (trustOptions != null) {
            tmf = trustOptions.getTrustManagerFactory(vertx);
            x509TrustManager = extractX509TrustManager(tmf);
            if (x509TrustManager == null) {
                throw new IllegalArgumentException("No X509TrustManager produced by TLS truststore configuration");
            }
        }

        // 4. Verify that a JDK SSLContext initializes cleanly with the full bundle
        SSLContext validationContext = SSLContext.getInstance("TLS");
        validationContext.init(
                kmf.getKeyManagers(),
                tmf != null ? tmf.getTrustManagers() : null,
                null);

        // 5. Extract non-secret certificate metadata for logging and API response
        X509Certificate leafCert = extractLeafCertificate(x509KeyManager);
        if (leafCert == null) {
            throw new IllegalArgumentException("No X.509 server certificate found in TLS key/certificate bundle");
        }
        String subject = leafCert.getSubjectX500Principal().getName();
        String serial = leafCert.getSerialNumber().toString(16);
        Instant notAfter = leafCert.getNotAfter() != null ? leafCert.getNotAfter().toInstant() : null;
        String fingerprint = computeCertSha256(leafCert);

        // 6. Compute watched files metadata & SHA-256 digest
        List<Path> watchedFiles = resolveWatchedFiles();
        String metaSignature = computeMetadataSignature(watchedFiles);
        String filesDigest = computeFilesSha256(watchedFiles);

        return new ValidatedBundle(
                x509KeyManager,
                x509TrustManager,
                subject,
                serial,
                notAfter,
                fingerprint,
                metaSignature,
                filesDigest);
    }

    List<Path> resolveWatchedFiles() {
        Set<Path> paths = new LinkedHashSet<>();

        String keystorePath = config.getSslKeystorePath();
        String certPath = config.getSslCertPath();
        String keyPath = config.getSslKeyPath();

        if (keystorePath != null && !keystorePath.isBlank()) {
            paths.add(Path.of(keystorePath));
        } else if (keyPath != null && isKeystoreExtension(keyPath)) {
            paths.add(Path.of(keyPath));
        } else {
            if (certPath != null && !certPath.isBlank()) {
                paths.add(Path.of(certPath));
            }
            if (keyPath != null && !keyPath.isBlank()) {
                paths.add(Path.of(keyPath));
            }
        }

        String truststorePath = config.getSslTruststorePath();
        String caCertPath = config.getSslCaCertPath();
        if (truststorePath != null && !truststorePath.isBlank()) {
            paths.add(Path.of(truststorePath));
        } else if (caCertPath != null && !caCertPath.isBlank()) {
            paths.add(Path.of(caCertPath));
        }

        return new ArrayList<>(paths);
    }

    private static boolean isKeystoreExtension(String path) {
        String lower = path.toLowerCase(Locale.ROOT);
        return lower.endsWith(".p12") || lower.endsWith(".pfx") || lower.endsWith(".jks");
    }

    private static String computeMetadataSignature(List<Path> files) {
        StringBuilder sb = new StringBuilder();
        for (Path path : files) {
            sb.append(path.toAbsolutePath().normalize()).append(':');
            try {
                BasicFileAttributes attrs = Files.readAttributes(path, BasicFileAttributes.class);
                sb.append(attrs.lastModifiedTime().toMillis()).append(':').append(attrs.size());
            } catch (IOException e) {
                sb.append("missing");
            }
            sb.append(';');
        }
        return sb.toString();
    }

    private static String computeFilesSha256(List<Path> files) throws IOException {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] buffer = new byte[8192];
            for (Path path : files) {
                md.update(path.toAbsolutePath().normalize().toString().getBytes(StandardCharsets.UTF_8));
                md.update((byte) 0);
                try (InputStream in = Files.newInputStream(path)) {
                    int read;
                    while ((read = in.read(buffer)) != -1) {
                        md.update(buffer, 0, read);
                    }
                }
                md.update((byte) 0);
            }
            return HexFormat.of().formatHex(md.digest());
        } catch (IOException e) {
            throw e;
        } catch (Exception e) {
            throw new IOException("Unable to compute SHA-256 digest", e);
        }
    }

    private static String computeCertSha256(X509Certificate cert) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            return HexFormat.of().formatHex(md.digest(cert.getEncoded()));
        } catch (CertificateEncodingException | java.security.NoSuchAlgorithmException e) {
            return "unknown";
        }
    }

    private static X509KeyManager extractX509KeyManager(KeyManagerFactory kmf) {
        if (kmf == null) {
            return null;
        }
        for (KeyManager km : kmf.getKeyManagers()) {
            if (km instanceof X509KeyManager x509) {
                return x509;
            }
        }
        return null;
    }

    private static X509TrustManager extractX509TrustManager(TrustManagerFactory tmf) {
        if (tmf == null) {
            return null;
        }
        for (TrustManager tm : tmf.getTrustManagers()) {
            if (tm instanceof X509TrustManager x509) {
                return x509;
            }
        }
        return null;
    }

    private static X509Certificate extractLeafCertificate(X509KeyManager keyManager) {
        for (String keyType : new String[]{"RSA", "EC", "DSA", "EdDSA", "RSASSA-PSS"}) {
            String[] aliases = keyManager.getServerAliases(keyType, null);
            if (aliases != null) {
                for (String alias : aliases) {
                    X509Certificate[] chain = keyManager.getCertificateChain(alias);
                    if (chain != null && chain.length > 0 && chain[0] != null) {
                        return chain[0];
                    }
                }
            }
        }
        return null;
    }

    private String sanitizeError(String message) {
        if (message == null || message.isBlank()) {
            return "TLS credential validation failed";
        }
        String sanitized = message;
        String keyPassword = config.getSslKeyPassword();
        if (keyPassword != null && !keyPassword.isEmpty()) {
            sanitized = sanitized.replace(keyPassword, "[REDACTED]");
        }
        String trustPassword = config.getSslTruststorePassword();
        if (trustPassword != null && !trustPassword.isEmpty()) {
            sanitized = sanitized.replace(trustPassword, "[REDACTED]");
        }
        return sanitized;
    }

    public record ReloadResult(
            Instant reloadedAt,
            long reloadCount,
            String certificateSubject,
            String certificateSerial,
            Instant certificateNotAfter,
            String fingerprint) {
    }

    private record ValidatedBundle(
            X509KeyManager keyManager,
            X509TrustManager trustManager,
            String certificateSubject,
            String certificateSerial,
            Instant certificateNotAfter,
            String certificateFingerprint,
            String metaSignature,
            String filesDigest) {
    }

    /**
     * Thread-safe delegating X509ExtendedKeyManager allowing atomic hot-swap of server credentials.
     */
    static final class ReloadableX509KeyManager extends X509ExtendedKeyManager {

        private final AtomicReference<X509KeyManager> delegateRef = new AtomicReference<>();

        void setDelegate(X509KeyManager delegate) {
            delegateRef.set(delegate);
        }

        private X509KeyManager current() {
            X509KeyManager km = delegateRef.get();
            if (km == null) {
                throw new IllegalStateException("TLS KeyManager has not been initialized");
            }
            return km;
        }

        @Override
        public String[] getClientAliases(String keyType, Principal[] issuers) {
            return current().getClientAliases(keyType, issuers);
        }

        @Override
        public String chooseClientAlias(String[] keyType, Principal[] issuers, Socket socket) {
            return current().chooseClientAlias(keyType, issuers, socket);
        }

        @Override
        public String[] getServerAliases(String keyType, Principal[] issuers) {
            return current().getServerAliases(keyType, issuers);
        }

        @Override
        public String chooseServerAlias(String keyType, Principal[] issuers, Socket socket) {
            return current().chooseServerAlias(keyType, issuers, socket);
        }

        @Override
        public X509Certificate[] getCertificateChain(String alias) {
            return current().getCertificateChain(alias);
        }

        @Override
        public PrivateKey getPrivateKey(String alias) {
            return current().getPrivateKey(alias);
        }

        @Override
        public String chooseEngineClientAlias(String[] keyType, Principal[] issuers, SSLEngine engine) {
            X509KeyManager km = current();
            if (km instanceof X509ExtendedKeyManager extended) {
                return extended.chooseEngineClientAlias(keyType, issuers, engine);
            }
            return km.chooseClientAlias(keyType, issuers, null);
        }

        @Override
        public String chooseEngineServerAlias(String keyType, Principal[] issuers, SSLEngine engine) {
            X509KeyManager km = current();
            if (km instanceof X509ExtendedKeyManager extended) {
                return extended.chooseEngineServerAlias(keyType, issuers, engine);
            }
            return km.chooseServerAlias(keyType, issuers, null);
        }
    }

    /**
     * Thread-safe delegating X509ExtendedTrustManager allowing atomic hot-swap of CA truststores.
     */
    static final class ReloadableX509TrustManager extends X509ExtendedTrustManager {

        private final AtomicReference<X509TrustManager> delegateRef = new AtomicReference<>();

        void setDelegate(X509TrustManager delegate) {
            delegateRef.set(delegate);
        }

        private X509TrustManager current() throws CertificateException {
            X509TrustManager tm = delegateRef.get();
            if (tm == null) {
                throw new CertificateException("TLS TrustManager is not configured");
            }
            return tm;
        }

        @Override
        public void checkClientTrusted(X509Certificate[] chain, String authType) throws CertificateException {
            current().checkClientTrusted(chain, authType);
        }

        @Override
        public void checkServerTrusted(X509Certificate[] chain, String authType) throws CertificateException {
            current().checkServerTrusted(chain, authType);
        }

        @Override
        public X509Certificate[] getAcceptedIssuers() {
            X509TrustManager tm = delegateRef.get();
            return tm != null ? tm.getAcceptedIssuers() : new X509Certificate[0];
        }

        @Override
        public void checkClientTrusted(X509Certificate[] chain, String authType, Socket socket)
                throws CertificateException {
            X509TrustManager tm = current();
            if (tm instanceof X509ExtendedTrustManager extended) {
                extended.checkClientTrusted(chain, authType, socket);
            } else {
                tm.checkClientTrusted(chain, authType);
            }
        }

        @Override
        public void checkServerTrusted(X509Certificate[] chain, String authType, Socket socket)
                throws CertificateException {
            X509TrustManager tm = current();
            if (tm instanceof X509ExtendedTrustManager extended) {
                extended.checkServerTrusted(chain, authType, socket);
            } else {
                tm.checkServerTrusted(chain, authType);
            }
        }

        @Override
        public void checkClientTrusted(X509Certificate[] chain, String authType, SSLEngine engine)
                throws CertificateException {
            X509TrustManager tm = current();
            if (tm instanceof X509ExtendedTrustManager extended) {
                extended.checkClientTrusted(chain, authType, engine);
            } else {
                tm.checkClientTrusted(chain, authType);
            }
        }

        @Override
        public void checkServerTrusted(X509Certificate[] chain, String authType, SSLEngine engine)
                throws CertificateException {
            X509TrustManager tm = current();
            if (tm instanceof X509ExtendedTrustManager extended) {
                extended.checkServerTrusted(chain, authType, engine);
            } else {
                tm.checkServerTrusted(chain, authType);
            }
        }
    }
}
