package org.dynabot.mqtt;

import io.vertx.core.Future;
import io.vertx.core.Promise;
import io.vertx.core.Vertx;
import io.vertx.junit5.VertxExtension;
import io.vertx.junit5.VertxTestContext;
import io.vertx.mqtt.MqttServer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;

import java.lang.reflect.Proxy;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.*;

@ExtendWith(VertxExtension.class)
class MqttBrokerVerticleShutdownTest {

    @Test
    void stopClosesTcpSslAndWebSocketServers(Vertx vertx, VertxTestContext testContext) throws Throwable {
        AtomicBoolean tcpClosed = new AtomicBoolean(false);
        AtomicBoolean sslClosed = new AtomicBoolean(false);
        AtomicBoolean wsClosed = new AtomicBoolean(false);

        MqttBrokerVerticle verticle = new MqttBrokerVerticle();
        verticle.init(vertx, vertx.getOrCreateContext());
        verticle.setServersForTest(
                fakeServer(tcpClosed),
                fakeServer(sslClosed),
                fakeServer(wsClosed));

        Promise<Void> stopPromise = Promise.promise();
        verticle.stop(stopPromise);

        stopPromise.future().onComplete(testContext.succeeding(v -> testContext.verify(() -> {
            assertTrue(tcpClosed.get(), "MQTT TCP server must be closed on stop()");
            assertTrue(sslClosed.get(), "MQTT SSL server must be closed on stop()");
            assertTrue(wsClosed.get(), "MQTT WebSocket server must be closed on stop()");
            testContext.completeNow();
        })));

        assertTrue(testContext.awaitCompletion(5, TimeUnit.SECONDS));
    }

    private MqttServer fakeServer(AtomicBoolean closedFlag) {
        return (MqttServer) Proxy.newProxyInstance(
                MqttServer.class.getClassLoader(),
                new Class<?>[] { MqttServer.class },
                (proxy, method, args) -> {
                    if ("close".equals(method.getName())) {
                        closedFlag.set(true);
                        return Future.succeededFuture();
                    }
                    return null;
                });
    }
}
