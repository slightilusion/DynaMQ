package org.dynabot.testutil;

import io.vertx.core.Future;
import io.vertx.core.json.JsonObject;
import io.vertx.redis.client.RedisAPI;
import io.vertx.redis.client.Response;
import io.vertx.redis.client.ResponseType;

import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

/**
 * In-memory RedisAPI test double supporting strings, lists, TTLs (with controllable clock),
 * PubSub capture, and the Lua scripts used by RedisSessionManager and RedisOfflineMessageStore.
 */
public class InMemoryRedisAPI {

    private static class Entry {
        String value;
        List<String> list;
        long expiresAtMillis; // -1 means no expiry

        Entry(String value, long expiresAtMillis) {
            this.value = value;
            this.expiresAtMillis = expiresAtMillis;
        }

        Entry(List<String> list, long expiresAtMillis) {
            this.list = list;
            this.expiresAtMillis = expiresAtMillis;
        }
    }

    private final ConcurrentHashMap<String, Entry> store = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, Set<String>> sets = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, List<String>> publishedMessages = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, List<java.util.function.Consumer<String>>> pubSubListeners = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, AtomicInteger> commandCounts = new ConcurrentHashMap<>();
    private final Object luaLock = new Object();
    private final AtomicLong nowMillis = new AtomicLong(System.currentTimeMillis());
    private final AtomicInteger evalCount = new AtomicInteger(0);
    private volatile int sscanPageSize = Integer.MAX_VALUE;
    private final RedisAPI proxy;

    public InMemoryRedisAPI() {
        this.proxy = (RedisAPI) Proxy.newProxyInstance(
                RedisAPI.class.getClassLoader(),
                new Class<?>[]{RedisAPI.class},
                new Handler());
    }

    public RedisAPI api() {
        return proxy;
    }

    public void advanceClockMillis(long deltaMs) {
        nowMillis.addAndGet(deltaMs);
    }

    public long currentTimeMillis() {
        return nowMillis.get();
    }

    public int getEvalCount() {
        return evalCount.get();
    }

    public String getRaw(String key) {
        Entry e = getLiveEntry(key);
        return e != null ? e.value : null;
    }

    public List<String> getRawList(String key) {
        Entry e = getLiveEntry(key);
        if (e == null || e.list == null) {
            return Collections.emptyList();
        }
        synchronized (e.list) {
            return new ArrayList<>(e.list);
        }
    }

    public boolean hasTtl(String key) {
        Entry e = getLiveEntry(key);
        return e != null && e.expiresAtMillis > 0;
    }

    public long getTtlSeconds(String key) {
        Entry e = getLiveEntry(key);
        if (e == null) {
            return -2;
        }
        if (e.expiresAtMillis <= 0) {
            return -1;
        }
        long remainingMs = e.expiresAtMillis - nowMillis.get();
        return Math.max(0, (remainingMs + 999) / 1000);
    }

    public List<String> getPublishedMessages(String channel) {
        return publishedMessages.getOrDefault(channel, Collections.emptyList());
    }

    public void addPubSubListener(String channel, java.util.function.Consumer<String> listener) {
        pubSubListeners.computeIfAbsent(channel, k -> new CopyOnWriteArrayList<>()).add(listener);
    }

    public void setSscanPageSize(int pageSize) {
        this.sscanPageSize = Math.max(1, pageSize);
    }

    public int getCommandCount(String command) {
        AtomicInteger counter = commandCounts.get(command);
        return counter != null ? counter.get() : 0;
    }

    public int getTotalCommandCount() {
        int total = 0;
        for (AtomicInteger c : commandCounts.values()) {
            total += c.get();
        }
        return total;
    }

    public void resetCommandCounts() {
        commandCounts.clear();
    }

    public Set<String> getSetMembers(String key) {
        Set<String> s = sets.get(key);
        return s != null ? new LinkedHashSet<>(s) : Collections.emptySet();
    }

    private Entry getLiveEntry(String key) {
        Entry e = store.get(key);
        if (e == null) {
            return null;
        }
        if (e.expiresAtMillis > 0 && nowMillis.get() >= e.expiresAtMillis) {
            store.remove(key, e);
            return null;
        }
        return e;
    }

    private class Handler implements InvocationHandler {
        @Override
        @SuppressWarnings("unchecked")
        public Object invoke(Object proxy, Method method, Object[] args) {
            String name = method.getName();
            if (!"toString".equals(name) && !"hashCode".equals(name) && !"equals".equals(name)) {
                commandCounts.computeIfAbsent(name, k -> new AtomicInteger(0)).incrementAndGet();
            }
            switch (name) {
                case "set": {
                    List<String> list = (List<String>) args[0];
                    String key = list.get(0);
                    String val = list.get(1);
                    store.put(key, new Entry(val, -1));
                    return Future.succeededFuture(simpleString("OK"));
                }
                case "setex": {
                    String key = (String) args[0];
                    long seconds = Long.parseLong((String) args[1]);
                    String val = (String) args[2];
                    long exp = seconds > 0 ? nowMillis.get() + seconds * 1000L : -1;
                    store.put(key, new Entry(val, exp));
                    return Future.succeededFuture(simpleString("OK"));
                }
                case "get": {
                    String key = (String) args[0];
                    Entry e = getLiveEntry(key);
                    return Future.succeededFuture(e != null && e.value != null ? bulkString(e.value) : null);
                }
                case "mget": {
                    List<String> keys = (List<String>) args[0];
                    List<Response> responses = new ArrayList<>(keys.size());
                    for (String k : keys) {
                        Entry e = getLiveEntry(k);
                        responses.add(e != null && e.value != null ? bulkString(e.value) : null);
                    }
                    return Future.succeededFuture(multi(responses));
                }
                case "del": {
                    List<String> keys = (List<String>) args[0];
                    int deleted = 0;
                    for (String k : keys) {
                        Entry e = getLiveEntry(k);
                        if (e != null && store.remove(k) != null) {
                            deleted++;
                        }
                    }
                    return Future.succeededFuture(integer(deleted));
                }
                case "exists": {
                    List<String> keys = (List<String>) args[0];
                    int count = 0;
                    for (String k : keys) {
                        if (getLiveEntry(k) != null) {
                            count++;
                        }
                    }
                    return Future.succeededFuture(integer(count));
                }
                case "keys": {
                    String pattern = (String) args[0];
                    String prefix = pattern.endsWith("*") ? pattern.substring(0, pattern.length() - 1) : pattern;
                    List<Response> matched = new ArrayList<>();
                    for (String k : new ArrayList<>(store.keySet())) {
                        if (getLiveEntry(k) != null) {
                            if (pattern.endsWith("*") ? k.startsWith(prefix) : k.equals(pattern)) {
                                matched.add(bulkString(k));
                            }
                        }
                    }
                    return Future.succeededFuture(multi(matched));
                }
                case "scan": {
                    List<String> scanArgs = (List<String>) args[0];
                    String pattern = "*";
                    for (int i = 1; i < scanArgs.size() - 1; i++) {
                        if ("MATCH".equalsIgnoreCase(scanArgs.get(i))) {
                            pattern = scanArgs.get(i + 1);
                        }
                    }
                    String prefix = pattern.endsWith("*") ? pattern.substring(0, pattern.length() - 1) : pattern;
                    List<Response> matched = new ArrayList<>();
                    for (String k : new ArrayList<>(store.keySet())) {
                        if (getLiveEntry(k) != null) {
                            if (pattern.endsWith("*") ? k.startsWith(prefix) : k.equals(pattern)) {
                                matched.add(bulkString(k));
                            }
                        }
                    }
                    return Future.succeededFuture(multi(List.of(bulkString("0"), multi(matched))));
                }
                case "sadd": {
                    List<String> list = (List<String>) args[0];
                    String key = list.get(0);
                    Set<String> set = sets.computeIfAbsent(key, k -> ConcurrentHashMap.newKeySet());
                    int added = 0;
                    for (int i = 1; i < list.size(); i++) {
                        if (set.add(list.get(i))) {
                            added++;
                        }
                    }
                    return Future.succeededFuture(integer(added));
                }
                case "srem": {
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
                    return Future.succeededFuture(integer(removed));
                }
                case "expire": {
                    List<String> list = (List<String>) args[0];
                    String key = list.get(0);
                    long seconds = Long.parseLong(list.get(1));
                    Entry e = getLiveEntry(key);
                    if (e != null) {
                        e.expiresAtMillis = seconds > 0 ? nowMillis.get() + seconds * 1000L : -1;
                        return Future.succeededFuture(integer(1));
                    }
                    return Future.succeededFuture(integer(0));
                }
                case "hset":
                case "hdel": {
                    return Future.succeededFuture(integer(1));
                }
                case "smembers": {
                    String key = (String) args[0];
                    Set<String> set = sets.get(key);
                    if (set == null || set.isEmpty()) {
                        return Future.succeededFuture(multi(List.of()));
                    }
                    List<Response> items = new ArrayList<>();
                    for (String member : set) {
                        items.add(bulkString(member));
                    }
                    return Future.succeededFuture(multi(items));
                }
                case "sscan": {
                    List<String> scanArgs = (List<String>) args[0];
                    String key = scanArgs.get(0);
                    int cursor = Integer.parseInt(scanArgs.get(1));
                    int count = sscanPageSize;
                    for (int i = 2; i + 1 < scanArgs.size(); i++) {
                        if ("COUNT".equalsIgnoreCase(scanArgs.get(i))) {
                            count = Math.min(sscanPageSize, Integer.parseInt(scanArgs.get(i + 1)));
                            i++;
                        }
                    }
                    Set<String> set = sets.get(key);
                    List<String> members = set != null ? new ArrayList<>(set) : Collections.emptyList();
                    Collections.sort(members);
                    int start = Math.min(cursor, members.size());
                    int end = Math.min(start + Math.max(1, count), members.size());
                    List<Response> slice = new ArrayList<>(end - start);
                    for (int i = start; i < end; i++) {
                        slice.add(bulkString(members.get(i)));
                    }
                    String nextCursor = end >= members.size() ? "0" : String.valueOf(end);
                    return Future.succeededFuture(multi(List.of(bulkString(nextCursor), multi(slice))));
                }
                case "hgetall": {
                    return Future.succeededFuture(multi(List.of()));
                }
                case "incr": {
                    String key = (String) args[0];
                    Entry e = getLiveEntry(key);
                    long next = (e != null && e.value != null ? Long.parseLong(e.value) : 0L) + 1L;
                    store.put(key, new Entry(String.valueOf(next), -1));
                    return Future.succeededFuture(integer(next));
                }
                case "decr": {
                    String key = (String) args[0];
                    Entry e = getLiveEntry(key);
                    long next = (e != null && e.value != null ? Long.parseLong(e.value) : 0L) - 1L;
                    store.put(key, new Entry(String.valueOf(next), -1));
                    return Future.succeededFuture(integer(next));
                }
                case "publish": {
                    String channel = (String) args[0];
                    String msg = (String) args[1];
                    publishedMessages.computeIfAbsent(channel, k -> new CopyOnWriteArrayList<>()).add(msg);
                    List<java.util.function.Consumer<String>> listeners = pubSubListeners.get(channel);
                    if (listeners != null) {
                        for (java.util.function.Consumer<String> listener : listeners) {
                            listener.accept(msg);
                        }
                    }
                    return Future.succeededFuture(integer(1));
                }
                case "eval": {
                    evalCount.incrementAndGet();
                    List<String> evalArgs = (List<String>) args[0];
                    return handleEval(evalArgs);
                }
                case "toString":
                    return "InMemoryRedisAPI";
                case "hashCode":
                    return System.identityHashCode(this);
                case "equals":
                    return proxy == args[0];
                default:
                    throw new UnsupportedOperationException("Unsupported RedisAPI method in test double: " + name);
            }
        }

        private Future<Response> handleEval(List<String> evalArgs) {
            synchronized (luaLock) {
                String script = evalArgs.get(0);
                String key = evalArgs.get(2);

                if (script.contains("cjson.decode") && script.contains("for i = 1, #KEYS do")) {
                    // Atomic claim for cleanSession=true
                    int numKeys = Integer.parseInt(evalArgs.get(1));
                    String sessionKey = evalArgs.get(2);
                    int argvOffset = 2 + numKeys;
                    String requestingOwner = evalArgs.get(argvOffset);
                    String candidateJson = evalArgs.get(argvOffset + 1);
                    long ttlSeconds = Long.parseLong(evalArgs.get(argvOffset + 2));

                    Entry existing = getLiveEntry(sessionKey);
                    int status = 1;
                    if (existing != null && existing.value != null) {
                        try {
                            JsonObject doc = new JsonObject(existing.value);
                            Object ownerVal = doc.getValue("username");
                            if (!(ownerVal instanceof String owner) || owner.isBlank()
                                    || !owner.equals(requestingOwner)) {
                                return Future.succeededFuture(integer(0));
                            }
                            status = 2;
                        } catch (Exception e) {
                            return Future.succeededFuture(integer(0));
                        }
                    }
                    for (int i = 0; i < numKeys; i++) {
                        String k = evalArgs.get(2 + i);
                        store.remove(k);
                        sets.remove(k);
                    }
                    long exp = ttlSeconds > 0 ? nowMillis.get() + ttlSeconds * 1000L : -1;
                    store.put(sessionKey, new Entry(candidateJson, exp));
                    return Future.succeededFuture(integer(status));
                }

                if (script.contains("cjson.decode") && script.contains("'EXISTING'")) {
                    // Atomic claim/restore for cleanSession=false
                    String sessionKey = evalArgs.get(2);
                    String requestingOwner = evalArgs.get(3);
                    String candidateJson = evalArgs.get(4);
                    long ttlSeconds = Long.parseLong(evalArgs.get(5));

                    Entry existing = getLiveEntry(sessionKey);
                    if (existing != null && existing.value != null) {
                        try {
                            JsonObject doc = new JsonObject(existing.value);
                            Object ownerVal = doc.getValue("username");
                            if (!(ownerVal instanceof String owner) || owner.isBlank()
                                    || !owner.equals(requestingOwner)) {
                                return Future.succeededFuture(multi(List.of(bulkString("DENIED"))));
                            }
                            return Future.succeededFuture(multi(List.of(
                                    bulkString("EXISTING"), bulkString(existing.value))));
                        } catch (Exception e) {
                            return Future.succeededFuture(multi(List.of(bulkString("DENIED"))));
                        }
                    }
                    long exp = ttlSeconds > 0 ? nowMillis.get() + ttlSeconds * 1000L : -1;
                    store.put(sessionKey, new Entry(candidateJson, exp));
                    return Future.succeededFuture(multi(List.of(bulkString("CREATED"))));
                }

                if (script.contains("redis.call('srem', KEYS[2], ARGV[2])")
                        && script.contains("redis.call('get', KEYS[3])")) {
                    // Atomic failover claim: KEYS[1]=connKey, KEYS[2]=activeConnectionsKey, KEYS[3]=lwtKey
                    // ARGV[1]=expectedConnVal, ARGV[2]=clientId
                    String connKey = evalArgs.get(2);
                    String activeSetKey = evalArgs.get(3);
                    String lwtKey = evalArgs.get(4);
                    String expectedConnVal = evalArgs.get(5);
                    String clientId = evalArgs.get(6);

                    Entry connEntry = getLiveEntry(connKey);
                    if (connEntry == null || !expectedConnVal.equals(connEntry.value)) {
                        return Future.succeededFuture(multi(List.of(integer(0), bulkString(""))));
                    }
                    store.remove(connKey);
                    Set<String> activeSet = sets.get(activeSetKey);
                    if (activeSet != null) {
                        activeSet.remove(clientId);
                    }
                    Entry lwtEntry = getLiveEntry(lwtKey);
                    if (lwtEntry != null && lwtEntry.value != null) {
                        store.remove(lwtKey);
                        return Future.succeededFuture(multi(List.of(integer(1), bulkString(lwtEntry.value))));
                    }
                    return Future.succeededFuture(multi(List.of(integer(1), bulkString(""))));
                }

                if (script.contains("string.find(val") && script.contains("connectionId")) {
                    // Compare-and-delete LWT by connectionId
                    String expectedConnId = evalArgs.get(3);
                    Entry e = getLiveEntry(key);
                    if (e != null && e.value != null
                            && e.value.contains("\"connectionId\":\"" + expectedConnId + "\"")) {
                        store.remove(key);
                        return Future.succeededFuture(integer(1));
                    }
                    return Future.succeededFuture(integer(0));
                }

                if (script.contains("redis.call('del', KEYS[1])") && script.contains("redis.call('get', KEYS[1])")) {
                    // Compare-and-delete
                    String expected = evalArgs.get(3);
                    Entry e = getLiveEntry(key);
                    if (e != null && expected.equals(e.value)) {
                        store.remove(key);
                        return Future.succeededFuture(integer(1));
                    }
                    return Future.succeededFuture(integer(0));
                }

                if (script.contains("redis.call('expire', KEYS[1]") && script.contains("redis.call('get', KEYS[1])")) {
                    // Compare-and-expire
                    String expected = evalArgs.get(3);
                    long ttlSeconds = Long.parseLong(evalArgs.get(4));
                    Entry e = getLiveEntry(key);
                    if (e != null && expected.equals(e.value)) {
                        e.expiresAtMillis = nowMillis.get() + ttlSeconds * 1000L;
                        return Future.succeededFuture(integer(1));
                    }
                    return Future.succeededFuture(integer(0));
                }

                if (script.contains("RPUSH") && script.contains("LTRIM")) {
                    // Bounded FIFO enqueue + EXPIRE
                    String item = evalArgs.get(3);
                    int maxLen = Integer.parseInt(evalArgs.get(4));
                    long ttlSeconds = Long.parseLong(evalArgs.get(5));
                    Entry e = getLiveEntry(key);
                    if (e == null || e.list == null) {
                        e = new Entry(new ArrayList<>(), -1);
                        store.put(key, e);
                    }
                    int len;
                    synchronized (e.list) {
                        e.list.add(item);
                        if (maxLen > 0 && e.list.size() > maxLen) {
                            int excess = e.list.size() - maxLen;
                            e.list.subList(0, excess).clear();
                        }
                        len = e.list.size();
                    }
                    if (ttlSeconds > 0) {
                        e.expiresAtMillis = nowMillis.get() + ttlSeconds * 1000L;
                    }
                    return Future.succeededFuture(integer(len));
                }

                if (script.contains("LRANGE") && script.contains("DEL")) {
                    // Atomic FIFO drain
                    Entry e = getLiveEntry(key);
                    store.remove(key);
                    if (e == null || e.list == null) {
                        return Future.succeededFuture(multi(Collections.emptyList()));
                    }
                    List<Response> items = new ArrayList<>();
                    synchronized (e.list) {
                        for (String s : e.list) {
                            items.add(bulkString(s));
                        }
                    }
                    return Future.succeededFuture(multi(items));
                }

                throw new UnsupportedOperationException("Unsupported Lua script in InMemoryRedisAPI: " + script);
            }
        }
    }

    private static Response simpleString(String value) {
        return createResponse(ResponseType.SIMPLE, value, null, 0);
    }

    private static Response bulkString(String value) {
        return createResponse(ResponseType.BULK, value, null, 0);
    }

    private static Response integer(long value) {
        return createResponse(ResponseType.NUMBER, String.valueOf(value), null, value);
    }

    private static Response multi(List<Response> items) {
        return createResponse(ResponseType.MULTI, null, items, 0);
    }

    private static Response createResponse(ResponseType type, String strVal, List<Response> listVal, long longVal) {
        return (Response) Proxy.newProxyInstance(
                Response.class.getClassLoader(),
                new Class<?>[]{Response.class},
                (proxy, method, args) -> {
                    switch (method.getName()) {
                        case "type":
                            return type;
                        case "toString":
                            return strVal != null ? strVal : (listVal != null ? listVal.toString() : "null");
                        case "toInteger":
                            return (int) longVal;
                        case "toLong":
                            return longVal;
                        case "size":
                            return listVal != null ? listVal.size() : 0;
                        case "get":
                            if (args.length == 1 && args[0] instanceof Integer) {
                                return listVal != null ? listVal.get((Integer) args[0]) : null;
                            }
                            return null;
                        case "iterator":
                            return listVal != null ? listVal.iterator() : Collections.emptyIterator();
                        default:
                            return null;
                    }
                });
    }
}
