package org.dynabot.mqtt;

import io.vertx.core.Future;
import io.vertx.redis.client.RedisAPI;
import io.vertx.redis.client.Response;
import io.vertx.redis.client.impl.types.BulkType;
import io.vertx.redis.client.impl.types.MultiType;
import io.vertx.redis.client.impl.types.NumberType;
import io.vertx.redis.client.impl.types.SimpleStringType;

import java.lang.reflect.Proxy;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

/**
 * In-memory RedisAPI test double supporting strings, hashes, sets, counters, and key deletion
 * to test RedisSessionManager persistence and node restarts without an external Redis server.
 */
public class InMemoryRedisAPI {

    private final ConcurrentHashMap<String, String> strings = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, ConcurrentHashMap<String, String>> hashes = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, Set<String>> sets = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, AtomicLong> counters = new ConcurrentHashMap<>();

    private final RedisAPI proxy;

    @SuppressWarnings("unchecked")
    public InMemoryRedisAPI() {
        this.proxy = (RedisAPI) Proxy.newProxyInstance(
                RedisAPI.class.getClassLoader(),
                new Class<?>[]{RedisAPI.class},
                (p, method, args) -> {
                    String name = method.getName();
                    switch (name) {
                        case "get": {
                            String key = (String) args[0];
                            String val = strings.get(key);
                            if (val == null && counters.containsKey(key)) {
                                val = String.valueOf(counters.get(key).get());
                            }
                            return Future.succeededFuture(val != null ? BulkType.create(io.vertx.core.buffer.Buffer.buffer(val), false) : null);
                        }
                        case "set": {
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
                        case "del": {
                            List<String> keys = (List<String>) args[0];
                            long deleted = 0;
                            for (String key : keys) {
                                if (strings.remove(key) != null) deleted++;
                                if (hashes.remove(key) != null) deleted++;
                                if (sets.remove(key) != null) deleted++;
                                if (counters.remove(key) != null) deleted++;
                            }
                            return Future.succeededFuture(NumberType.create(deleted));
                        }
                        case "exists": {
                            List<String> keys = (List<String>) args[0];
                            long count = 0;
                            for (String key : keys) {
                                if (strings.containsKey(key) || hashes.containsKey(key) || sets.containsKey(key)) {
                                    count++;
                                }
                            }
                            return Future.succeededFuture(NumberType.create(count));
                        }
                        case "incr": {
                            String key = (String) args[0];
                            long val = counters.computeIfAbsent(key, k -> new AtomicLong(0)).incrementAndGet();
                            return Future.succeededFuture(NumberType.create(val));
                        }
                        case "decr": {
                            String key = (String) args[0];
                            long val = counters.computeIfAbsent(key, k -> new AtomicLong(0)).decrementAndGet();
                            return Future.succeededFuture(NumberType.create(val));
                        }
                        case "expire": {
                            return Future.succeededFuture(NumberType.create(1));
                        }
                        case "hset": {
                            List<String> list = (List<String>) args[0];
                            String key = list.get(0);
                            ConcurrentHashMap<String, String> map = hashes.computeIfAbsent(key, k -> new ConcurrentHashMap<>());
                            long added = 0;
                            for (int i = 1; i + 1 < list.size(); i += 2) {
                                if (map.put(list.get(i), list.get(i + 1)) == null) {
                                    added++;
                                }
                            }
                            return Future.succeededFuture(NumberType.create(added));
                        }
                        case "hdel": {
                            List<String> list = (List<String>) args[0];
                            String key = list.get(0);
                            ConcurrentHashMap<String, String> map = hashes.get(key);
                            long removed = 0;
                            if (map != null) {
                                for (int i = 1; i < list.size(); i++) {
                                    if (map.remove(list.get(i)) != null) {
                                        removed++;
                                    }
                                }
                                if (map.isEmpty()) {
                                    hashes.remove(key);
                                }
                            }
                            return Future.succeededFuture(NumberType.create(removed));
                        }
                        case "hgetall": {
                            String key = (String) args[0];
                            Map<String, String> map = hashes.get(key);
                            if (map == null || map.isEmpty()) {
                                return Future.succeededFuture(MultiType.create(0, false));
                            }
                            MultiType multi = MultiType.create(map.size() * 2, false);
                            for (Map.Entry<String, String> entry : map.entrySet()) {
                                multi.add(BulkType.create(io.vertx.core.buffer.Buffer.buffer(entry.getKey()), false));
                                multi.add(BulkType.create(io.vertx.core.buffer.Buffer.buffer(entry.getValue()), false));
                            }
                            return Future.succeededFuture(multi);
                        }
                        case "sadd": {
                            List<String> list = (List<String>) args[0];
                            String key = list.get(0);
                            Set<String> set = sets.computeIfAbsent(key, k -> ConcurrentHashMap.newKeySet());
                            long added = 0;
                            for (int i = 1; i < list.size(); i++) {
                                if (set.add(list.get(i))) {
                                    added++;
                                }
                            }
                            return Future.succeededFuture(NumberType.create(added));
                        }
                        case "srem": {
                            List<String> list = (List<String>) args[0];
                            String key = list.get(0);
                            Set<String> set = sets.get(key);
                            long removed = 0;
                            if (set != null) {
                                for (int i = 1; i < list.size(); i++) {
                                    if (set.remove(list.get(i))) {
                                        removed++;
                                    }
                                }
                                if (set.isEmpty()) {
                                    sets.remove(key);
                                }
                            }
                            return Future.succeededFuture(NumberType.create(removed));
                        }
                        case "smembers": {
                            String key = (String) args[0];
                            Set<String> set = sets.get(key);
                            if (set == null || set.isEmpty()) {
                                return Future.succeededFuture(MultiType.create(0, false));
                            }
                            MultiType multi = MultiType.create(set.size(), false);
                            for (String item : set) {
                                multi.add(BulkType.create(io.vertx.core.buffer.Buffer.buffer(item), false));
                            }
                            return Future.succeededFuture(multi);
                        }
                        case "publish":
                            return Future.succeededFuture(NumberType.create(1));
                        case "eval": {
                            List<String> evalArgs = (List<String>) args[0];
                            String script = evalArgs.get(0);
                            String key = evalArgs.get(2);
                            if (script.contains("string.find(val") && script.contains("connectionId")) {
                                String expectedConnId = evalArgs.get(3);
                                String current = strings.get(key);
                                if (current != null && current.contains("\"connectionId\":\"" + expectedConnId + "\"")) {
                                    strings.remove(key);
                                    return Future.succeededFuture(NumberType.create(1));
                                }
                                return Future.succeededFuture(NumberType.create(0));
                            }
                            if (script.contains("redis.call('del', KEYS[1])")
                                    && script.contains("redis.call('get', KEYS[1])")) {
                                String expected = evalArgs.get(3);
                                String current = strings.get(key);
                                if (expected != null && expected.equals(current)) {
                                    strings.remove(key);
                                    return Future.succeededFuture(NumberType.create(1));
                                }
                                return Future.succeededFuture(NumberType.create(0));
                            }
                            return Future.succeededFuture(NumberType.create(0));
                        }
                        default:
                            throw new UnsupportedOperationException("Unimplemented RedisAPI method: " + name);
                    }
                });
    }

    public RedisAPI api() {
        return proxy;
    }

    public boolean hasKey(String key) {
        return strings.containsKey(key) || hashes.containsKey(key) || sets.containsKey(key);
    }

    public Map<String, String> getHash(String key) {
        return hashes.get(key);
    }

    public Set<String> getSet(String key) {
        return sets.get(key);
    }
}
