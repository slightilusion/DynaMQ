package org.dynabot.mqtt;

import io.netty.handler.codec.mqtt.MqttConnectReturnCode;
import io.netty.handler.codec.mqtt.MqttQoS;
import io.vertx.core.Future;
import io.vertx.core.Handler;
import io.vertx.core.buffer.Buffer;
import io.vertx.mqtt.MqttEndpoint;
import io.vertx.mqtt.messages.MqttPublishMessage;

import java.lang.reflect.Proxy;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Lightweight recording test double for Vert.x MqttEndpoint without external mocking dependencies.
 */
public class TestMqttEndpoint {

    public record SentPublish(String topic, byte[] payload, int qos, boolean dup, boolean retain, int messageId) {}

    private final String clientId;
    private final boolean cleanSession;
    private final AtomicBoolean connected = new AtomicBoolean(true);
    private final AtomicBoolean accepted = new AtomicBoolean(false);
    private volatile boolean sessionPresent;

    public final List<SentPublish> sentPublishes = new CopyOnWriteArrayList<>();
    public final List<Integer> sentPubacks = new CopyOnWriteArrayList<>();
    public final List<Integer> sentPubrecs = new CopyOnWriteArrayList<>();
    public final List<Integer> sentPubrels = new CopyOnWriteArrayList<>();
    public final List<Integer> sentPubcomps = new CopyOnWriteArrayList<>();
    public final List<MqttConnectReturnCode> rejectedCodes = new CopyOnWriteArrayList<>();

    private final MqttEndpoint proxy;

    public TestMqttEndpoint(String clientId, boolean cleanSession) {
        this.clientId = clientId;
        this.cleanSession = cleanSession;
        this.proxy = (MqttEndpoint) Proxy.newProxyInstance(
                MqttEndpoint.class.getClassLoader(),
                new Class<?>[]{MqttEndpoint.class},
                (p, method, args) -> {
                    String name = method.getName();
                    switch (name) {
                        case "clientIdentifier":
                            return this.clientId;
                        case "isCleanSession":
                            return this.cleanSession;
                        case "isConnected":
                            return this.connected.get();
                        case "keepAliveTimeSeconds":
                            return 60;
                        case "auth":
                        case "will":
                        case "remoteAddress":
                            return null;
                        case "accept":
                            this.accepted.set(true);
                            this.sessionPresent = args != null && args.length > 0 && Boolean.TRUE.equals(args[0]);
                            return p;
                        case "close":
                            this.connected.set(false);
                            return null;
                        case "publish": {
                            String topic = (String) args[0];
                            Buffer payload = (Buffer) args[1];
                            MqttQoS qos = (MqttQoS) args[2];
                            boolean dup = (Boolean) args[3];
                            boolean retain = (Boolean) args[4];
                            int messageId = args.length >= 6 && args[5] instanceof Integer ? (Integer) args[5] : 0;
                            sentPublishes.add(new SentPublish(
                                    topic,
                                    payload != null ? payload.getBytes() : new byte[0],
                                    qos.value(),
                                    dup,
                                    retain,
                                    messageId));
                            return Future.succeededFuture(messageId);
                        }
                        case "publishAcknowledge":
                            sentPubacks.add((Integer) args[0]);
                            return p;
                        case "publishReceived":
                            sentPubrecs.add((Integer) args[0]);
                            return p;
                        case "publishRelease":
                            sentPubrels.add((Integer) args[0]);
                            return p;
                        case "publishComplete":
                            sentPubcomps.add((Integer) args[0]);
                            return p;
                        case "subscribeAcknowledge":
                        case "unsubscribeAcknowledge":
                            return p;
                        case "reject":
                            if (args != null && args.length > 0 && args[0] instanceof MqttConnectReturnCode code) {
                                rejectedCodes.add(code);
                            }
                            return p;
                        case "toString":
                            return "TestMqttEndpoint(" + clientId + ")";
                        case "hashCode":
                            return System.identityHashCode(p);
                        case "equals":
                            return p == args[0];
                        default:
                            if (method.getReturnType() == MqttEndpoint.class) {
                                return p;
                            }
                            if (method.getReturnType() == boolean.class) {
                                return false;
                            }
                            if (method.getReturnType() == int.class) {
                                return 0;
                            }
                            return null;
                    }
                });
    }

    public MqttEndpoint endpoint() {
        return proxy;
    }

    public void setConnected(boolean value) {
        connected.set(value);
    }

    public boolean isAccepted() {
        return accepted.get();
    }

    public boolean isSessionPresent() {
        return sessionPresent;
    }

    public static MqttPublishMessage createPublishMessage(String topic, String payload, MqttQoS qos,
            boolean dup, boolean retain, int messageId) {
        return (MqttPublishMessage) Proxy.newProxyInstance(
                MqttPublishMessage.class.getClassLoader(),
                new Class<?>[]{MqttPublishMessage.class},
                (p, method, args) -> {
                    switch (method.getName()) {
                        case "topicName":
                            return topic;
                        case "payload":
                            return Buffer.buffer(payload);
                        case "qosLevel":
                            return qos;
                        case "isDup":
                            return dup;
                        case "isRetain":
                            return retain;
                        case "messageId":
                            return messageId;
                        default:
                            return null;
                    }
                });
    }
}
