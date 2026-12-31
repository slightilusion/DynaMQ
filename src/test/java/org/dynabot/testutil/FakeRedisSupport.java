package org.dynabot.testutil;

import io.vertx.core.Future;
import io.vertx.core.Handler;
import io.vertx.redis.client.Command;
import io.vertx.redis.client.Redis;
import io.vertx.redis.client.RedisAPI;
import io.vertx.redis.client.RedisConnection;
import io.vertx.redis.client.Request;
import io.vertx.redis.client.Response;
import io.vertx.redis.client.ResponseType;
import io.vertx.redis.client.impl.types.BulkType;
import io.vertx.redis.client.impl.types.MultiType;
import io.vertx.redis.client.impl.types.NumberType;
import io.vertx.redis.client.impl.types.SimpleStringType;

import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.regex.Pattern;

/**
 * In-memory fake RedisAPI and RedisConnection helpers for unit/integration tests.
 * Explicitly fails any test that invokes Redis KEYS.
 */
public final class FakeRedisSupport {

    private FakeRedisSupport() {
    }

    public static class InMemoryRedis {
        public final Map<String, String> strings = new ConcurrentHashMap<>();
        public final Map<String, Map<String, String>> hashes = new ConcurrentHashMap<>();
        public final Map<String, Set<String>> sets = new ConcurrentHashMap<>();
        public final Map<String, List<String>> lists = new ConcurrentHashMap<>();
        public final List<String> commandsExecuted = new CopyOnWriteArrayList<>();
        public final List<String> publishedMessages = new CopyOnWriteArrayList<>();
        public final AtomicInteger scanCallCount = new AtomicInteger(0);
        public final AtomicInteger scardCallCount = new AtomicInteger(0);
        public final AtomicInteger mgetCallCount = new AtomicInteger(0);
        public volatile int scanPageSize = 2;

        public RedisAPI api() {
            return (RedisAPI) Proxy.newProxyInstance(
                    RedisAPI.class.getClassLoader(),
                    new Class<?>[] { RedisAPI.class },
                    (proxy, method, args) -> {
                        String name = method.getName();
                        commandsExecuted.add(name);

                        switch (name) {
                            case "keys":
                                throw new AssertionError("Forbidden Redis KEYS command invoked with args: "
                                        + (args != null && args.length > 0 ? args[0] : ""));
                            case "get": {
                                String key = (String) args[0];
                                String val = strings.get(key);
                                return Future.succeededFuture(val != null ? bulk(val) : null);
                            }
                            case "set": {
                                @SuppressWarnings("unchecked")
                                List<String> list = (List<String>) args[0];
                                strings.put(list.get(0), list.get(1));
                                return Future.succeededFuture(SimpleStringType.OK);
                            }
                            case "setex": {
                                String key = (String) args[0];
                                String val = (String) args[2];
                                strings.put(key, val);
                                return Future.succeededFuture(SimpleStringType.OK);
                            }
                            case "lpush": {
                                @SuppressWarnings("unchecked")
                                List<String> listArgs = (List<String>) args[0];
                                String key = listArgs.get(0);
                                List<String> target = lists.computeIfAbsent(key,
                                        k -> Collections.synchronizedList(new ArrayList<>()));
                                synchronized (target) {
                                    for (int i = 1; i < listArgs.size(); i++) {
                                        target.add(0, listArgs.get(i));
                                    }
                                    return Future.succeededFuture(NumberType.create(target.size()));
                                }
                            }
                            case "ltrim": {
                                String key = (String) args[0];
                                int start = Integer.parseInt((String) args[1]);
                                int stop = Integer.parseInt((String) args[2]);
                                List<String> target = lists.get(key);
                                if (target != null) {
                                    synchronized (target) {
                                        int size = target.size();
                                        if (start < 0) start = Math.max(0, size + start);
                                        if (stop < 0) stop = size + stop;
                                        if (start > stop || start >= size) {
                                            target.clear();
                                        } else {
                                            int end = Math.min(stop + 1, size);
                                            List<String> kept = new ArrayList<>(target.subList(start, end));
                                            target.clear();
                                            target.addAll(kept);
                                        }
                                    }
                                }
                                return Future.succeededFuture(SimpleStringType.OK);
                            }
                            case "lrange": {
                                String key = (String) args[0];
                                int start = Integer.parseInt((String) args[1]);
                                int stop = Integer.parseInt((String) args[2]);
                                List<String> target = lists.get(key);
                                if (target == null) {
                                    return Future.succeededFuture(MultiType.create(0, false));
                                }
                                synchronized (target) {
                                    int size = target.size();
                                    if (start < 0) start = Math.max(0, size + start);
                                    if (stop < 0) stop = size + stop;
                                    if (start > stop || start >= size) {
                                        return Future.succeededFuture(MultiType.create(0, false));
                                    }
                                    int end = Math.min(stop + 1, size);
                                    MultiType multi = MultiType.create(end - start, false);
                                    for (int i = start; i < end; i++) {
                                        multi.add(bulk(target.get(i)));
                                    }
                                    return Future.succeededFuture(multi);
                                }
                            }
                            case "llen": {
                                String key = (String) args[0];
                                List<String> target = lists.get(key);
                                return Future.succeededFuture(NumberType.create(target != null ? target.size() : 0));
                            }
                            case "mget": {
                                mgetCallCount.incrementAndGet();
                                @SuppressWarnings("unchecked")
                                List<String> keys = (List<String>) args[0];
                                MultiType multi = MultiType.create(keys.size(), false);
                                for (String k : keys) {
                                    String val = strings.get(k);
                                    multi.add(val != null ? bulk(val) : null);
                                }
                                return Future.succeededFuture(multi);
                            }
                            case "del": {
                                @SuppressWarnings("unchecked")
                                List<String> keys = (List<String>) args[0];
                                int deleted = 0;
                                for (String k : keys) {
                                    if (strings.remove(k) != null) deleted++;
                                    if (hashes.remove(k) != null) deleted++;
                                    if (sets.remove(k) != null) deleted++;
                                }
                                return Future.succeededFuture(NumberType.create(deleted));
                            }
                            case "exists": {
                                @SuppressWarnings("unchecked")
                                List<String> keys = (List<String>) args[0];
                                int count = 0;
                                for (String k : keys) {
                                    if (strings.containsKey(k) || hashes.containsKey(k) || sets.containsKey(k)) {
                                        count++;
                                    }
                                }
                                return Future.succeededFuture(NumberType.create(count));
                            }
                            case "hset": {
                                @SuppressWarnings("unchecked")
                                List<String> list = (List<String>) args[0];
                                String key = list.get(0);
                                Map<String, String> hash = hashes.computeIfAbsent(key, k -> new ConcurrentHashMap<>());
                                int added = 0;
                                for (int i = 1; i + 1 < list.size(); i += 2) {
                                    if (hash.put(list.get(i), list.get(i + 1)) == null) {
                                        added++;
                                    }
                                }
                                return Future.succeededFuture(NumberType.create(added));
                            }
                            case "hget": {
                                String key = (String) args[0];
                                String field = (String) args[1];
                                Map<String, String> hash = hashes.get(key);
                                String val = hash != null ? hash.get(field) : null;
                                return Future.succeededFuture(val != null ? bulk(val) : null);
                            }
                            case "hgetall": {
                                String key = (String) args[0];
                                Map<String, String> hash = hashes.getOrDefault(key, Collections.emptyMap());
                                MultiType multi = MultiType.create(hash.size() * 2, true);
                                for (Map.Entry<String, String> entry : hash.entrySet()) {
                                    multi.add(bulk(entry.getKey()));
                                    multi.add(bulk(entry.getValue()));
                                }
                                return Future.succeededFuture(multi);
                            }
                            case "hdel": {
                                @SuppressWarnings("unchecked")
                                List<String> list = (List<String>) args[0];
                                String key = list.get(0);
                                Map<String, String> hash = hashes.get(key);
                                int removed = 0;
                                if (hash != null) {
                                    for (int i = 1; i < list.size(); i++) {
                                        if (hash.remove(list.get(i)) != null) {
                                            removed++;
                                        }
                                    }
                                }
                                return Future.succeededFuture(NumberType.create(removed));
                            }
                            case "sadd": {
                                @SuppressWarnings("unchecked")
                                List<String> list = (List<String>) args[0];
                                String key = list.get(0);
                                Set<String> set = sets.computeIfAbsent(key,
                                        k -> Collections.synchronizedSet(new LinkedHashSet<>()));
                                int added = 0;
                                for (int i = 1; i < list.size(); i++) {
                                    if (set.add(list.get(i))) {
                                        added++;
                                    }
                                }
                                return Future.succeededFuture(NumberType.create(added));
                            }
                            case "srem": {
                                @SuppressWarnings("unchecked")
                                List<String> list = (List<String>) args[0];
                                String key = list.get(0);
                                Set<String> set = sets.get(key);
                                int removed = 0;
                                if (set != null) {
                                    for (int i = 1; i < list.size(); i++) {
                                        if (set.remove(list.get(i))) {
                                            removed++;
                                        }
                                    }
                                }
                                return Future.succeededFuture(NumberType.create(removed));
                            }
                            case "smembers": {
                                String key = (String) args[0];
                                Set<String> set = sets.getOrDefault(key, Collections.emptySet());
                                MultiType multi = MultiType.create(set.size(), false);
                                for (String member : set) {
                                    multi.add(bulk(member));
                                }
                                return Future.succeededFuture(multi);
                            }
                            case "scard": {
                                scardCallCount.incrementAndGet();
                                String key = (String) args[0];
                                Set<String> set = sets.get(key);
                                return Future.succeededFuture(NumberType.create(set != null ? set.size() : 0));
                            }
                            case "scan": {
                                scanCallCount.incrementAndGet();
                                @SuppressWarnings("unchecked")
                                List<String> list = (List<String>) args[0];
                                int cursor = Integer.parseInt(list.get(0));
                                String pattern = "*";
                                int count = scanPageSize;
                                for (int i = 1; i + 1 < list.size(); i++) {
                                    if ("MATCH".equalsIgnoreCase(list.get(i))) {
                                        pattern = list.get(i + 1);
                                        i++;
                                    } else if ("COUNT".equalsIgnoreCase(list.get(i))) {
                                        count = Math.min(scanPageSize, Integer.parseInt(list.get(i + 1)));
                                        i++;
                                    }
                                }
                                List<String> allKeys = collectMatchingKeys(pattern);
                                int start = Math.min(cursor, allKeys.size());
                                int end = Math.min(start + Math.max(1, count), allKeys.size());
                                List<String> slice = allKeys.subList(start, end);
                                String nextCursor = end >= allKeys.size() ? "0" : String.valueOf(end);

                                MultiType keysMulti = MultiType.create(slice.size(), false);
                                for (String k : slice) {
                                    keysMulti.add(bulk(k));
                                }
                                MultiType result = MultiType.create(2, false);
                                result.add(bulk(nextCursor));
                                result.add(keysMulti);
                                return Future.succeededFuture(result);
                            }
                            case "publish": {
                                String channel = (String) args[0];
                                String message = (String) args[1];
                                publishedMessages.add(channel + "::" + message);
                                return Future.succeededFuture(NumberType.create(1));
                            }
                            case "expire":
                                return Future.succeededFuture(NumberType.create(1));
                            case "incr": {
                                String key = (String) args[0];
                                long next = Long.parseLong(strings.getOrDefault(key, "0")) + 1L;
                                strings.put(key, String.valueOf(next));
                                return Future.succeededFuture(NumberType.create(next));
                            }
                            case "decr": {
                                String key = (String) args[0];
                                long next = Long.parseLong(strings.getOrDefault(key, "0")) - 1L;
                                strings.put(key, String.valueOf(next));
                                return Future.succeededFuture(NumberType.create(next));
                            }
                            case "close":
                                return null;
                            case "toString":
                                return "FakeInMemoryRedisAPI";
                            default:
                                throw new UnsupportedOperationException("Unsupported fake RedisAPI method: " + name);
                        }
                    });
        }

        private List<String> collectMatchingKeys(String glob) {
            Set<String> all = new LinkedHashSet<>();
            all.addAll(strings.keySet());
            all.addAll(hashes.keySet());
            all.addAll(sets.keySet());

            Pattern regex = globToRegex(glob);
            List<String> matched = new ArrayList<>();
            for (String key : all) {
                if (regex.matcher(key).matches()) {
                    matched.add(key);
                }
            }
            matched.sort(Comparator.naturalOrder());
            return matched;
        }

        private static Pattern globToRegex(String glob) {
            StringBuilder sb = new StringBuilder("^");
            for (int i = 0; i < glob.length(); i++) {
                char c = glob.charAt(i);
                if (c == '*') {
                    sb.append(".*");
                } else if (c == '?') {
                    sb.append(".");
                } else {
                    sb.append(Pattern.quote(String.valueOf(c)));
                }
            }
            sb.append("$");
            return Pattern.compile(sb.toString());
        }
    }

    public static BulkType bulk(String s) {
        return BulkType.create(io.vertx.core.buffer.Buffer.buffer(s.getBytes(StandardCharsets.UTF_8)), false);
    }

    /**
     * Controllable fake RedisConnection that allows triggering exceptionHandler, endHandler,
     * and Pub/Sub messages in tests, and records sent Redis commands.
     */
    public static class ControllableRedisConnection {
        private volatile Handler<Throwable> exceptionHandler;
        private volatile Handler<Void> endHandler;
        private volatile Handler<Response> messageHandler;
        private volatile boolean closed = false;
        private final List<Request> sentRequests = new CopyOnWriteArrayList<>();
        private final List<String> sentCommands = new CopyOnWriteArrayList<>();
        private final RedisConnection proxy;

        public ControllableRedisConnection() {
            this.proxy = (RedisConnection) Proxy.newProxyInstance(
                    RedisConnection.class.getClassLoader(),
                    new Class<?>[] { RedisConnection.class },
                    (p, method, args) -> {
                        switch (method.getName()) {
                            case "exceptionHandler":
                                @SuppressWarnings("unchecked")
                                Handler<Throwable> eh = (Handler<Throwable>) args[0];
                                this.exceptionHandler = eh;
                                return p;
                            case "endHandler":
                                @SuppressWarnings("unchecked")
                                Handler<Void> endH = (Handler<Void>) args[0];
                                this.endHandler = endH;
                                return p;
                            case "handler":
                                @SuppressWarnings("unchecked")
                                Handler<Response> mh = (Handler<Response>) args[0];
                                this.messageHandler = mh;
                                return p;
                            case "send":
                                if (args != null && args.length > 0 && args[0] instanceof Request req) {
                                    sentRequests.add(req);
                                    sentCommands.add(req.toString());
                                }
                                return Future.succeededFuture(SimpleStringType.OK);
                            case "close":
                                closed = true;
                                return Future.succeededFuture();
                            case "toString":
                                return "ControllableRedisConnection";
                            default:
                                return null;
                        }
                    });
        }

        public RedisConnection connection() {
            return proxy;
        }

        public void triggerException(Throwable err) {
            Handler<Throwable> h = exceptionHandler;
            if (h != null) {
                h.handle(err);
            }
        }

        public void triggerEnd() {
            Handler<Void> h = endHandler;
            if (h != null) {
                h.handle(null);
            }
        }

        public void triggerMessage(String channel, String payload) {
            Handler<Response> h = messageHandler;
            if (h != null) {
                MultiType msg = MultiType.create(3, false);
                msg.add(bulk("message"));
                msg.add(bulk(channel));
                msg.add(bulk(payload));
                h.handle(msg);
            }
        }

        public boolean hasExceptionHandler() {
            return exceptionHandler != null;
        }

        public boolean hasEndHandler() {
            return endHandler != null;
        }

        public boolean hasMessageHandler() {
            return messageHandler != null;
        }

        public List<Request> getSentRequests() {
            return Collections.unmodifiableList(sentRequests);
        }

        public List<String> getSentCommands() {
            return Collections.unmodifiableList(sentCommands);
        }

        public boolean isClosed() {
            return closed;
        }
    }

    public static Redis fakeRedisClient(java.util.function.Supplier<Future<RedisConnection>> connectSupplier,
            Runnable onClose) {
        return (Redis) Proxy.newProxyInstance(
                Redis.class.getClassLoader(),
                new Class<?>[] { Redis.class },
                (p, method, args) -> {
                    switch (method.getName()) {
                        case "connect":
                            return connectSupplier.get();
                        case "close":
                            if (onClose != null) {
                                onClose.run();
                            }
                            return null;
                        case "toString":
                            return "FakeRedis";
                        default:
                            return null;
                    }
                });
    }
}
