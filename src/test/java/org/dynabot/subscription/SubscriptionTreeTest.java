package org.dynabot.subscription;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Unit tests for MQTT 3.1.1 Section 4.7 topic matching, $SYS isolation,
 * parity between match() and topicMatches(), and trie node pruning.
 */
class SubscriptionTreeTest {

    @Test
    void testHashMatchesParentLevel() {
        SubscriptionTree tree = new SubscriptionTree();
        tree.addSubscription("c1", "a/b/#", 1);
        tree.addSubscription("c2", "a/+/#", 2);
        tree.addSubscription("c3", "a/#", 1);
        tree.addSubscription("c4", "+/#", 0);

        // a/b/# and a/+/# must match parent level "a/b"
        Map<String, Integer> matchAB = tree.match("a/b");
        assertEquals(Map.of("c1", 1, "c2", 2, "c3", 1, "c4", 0), matchAB);

        // a/b/# and a/+/# match trailing slash and deeper levels
        assertEquals(Map.of("c1", 1, "c2", 2, "c3", 1, "c4", 0), tree.match("a/b/"));
        assertEquals(Map.of("c1", 1, "c2", 2, "c3", 1, "c4", 0), tree.match("a/b/c/d"));

        // a/# and +/# match parent level "a"
        assertEquals(Map.of("c3", 1, "c4", 0), tree.match("a"));

        // a/b/# must NOT match sibling "a/c"
        Map<String, Integer> matchAC = tree.match("a/c");
        assertFalse(matchAC.containsKey("c1"));
        assertEquals(Map.of("c2", 2, "c3", 1, "c4", 0), matchAC);
    }

    @Test
    void testLeadingAndTrailingSlashes() {
        SubscriptionTree tree = new SubscriptionTree();
        tree.addSubscription("exactTrailing", "a/b/", 1);
        tree.addSubscription("exactNoTrailing", "a/b", 1);
        tree.addSubscription("plusTrailing", "a/b/+", 1);
        tree.addSubscription("rootSlash", "/", 1);
        tree.addSubscription("rootSlashPlus", "/+", 1);
        tree.addSubscription("rootSlashHash", "/#", 1);
        tree.addSubscription("singlePlus", "+", 1);
        tree.addSubscription("doublePlus", "+/+", 1);

        // "a/b/" matches exactTrailing and plusTrailing, NOT exactNoTrailing
        Map<String, Integer> matchTrailing = tree.match("a/b/");
        assertTrue(matchTrailing.containsKey("exactTrailing"));
        assertTrue(matchTrailing.containsKey("plusTrailing"));
        assertFalse(matchTrailing.containsKey("exactNoTrailing"));

        // "a/b" matches exactNoTrailing and doublePlus, NOT exactTrailing or plusTrailing
        Map<String, Integer> matchNoTrailing = tree.match("a/b");
        assertTrue(matchNoTrailing.containsKey("exactNoTrailing"));
        assertTrue(matchNoTrailing.containsKey("doublePlus"));
        assertFalse(matchNoTrailing.containsKey("exactTrailing"));
        assertFalse(matchNoTrailing.containsKey("plusTrailing"));

        // "/" has two empty levels: matches "/", "/+", "/#", "+/+", NOT "+"
        Map<String, Integer> matchSlash = tree.match("/");
        assertTrue(matchSlash.containsKey("rootSlash"));
        assertTrue(matchSlash.containsKey("rootSlashPlus"));
        assertTrue(matchSlash.containsKey("rootSlashHash"));
        assertTrue(matchSlash.containsKey("doublePlus"));
        assertFalse(matchSlash.containsKey("singlePlus"));

        // "/finance" matches "/+", "/#", "+/+", NOT "+" or "/"
        Map<String, Integer> matchLeading = tree.match("/finance");
        assertTrue(matchLeading.containsKey("rootSlashPlus"));
        assertTrue(matchLeading.containsKey("rootSlashHash"));
        assertTrue(matchLeading.containsKey("doublePlus"));
        assertFalse(matchLeading.containsKey("singlePlus"));
        assertFalse(matchLeading.containsKey("rootSlash"));
    }

    @Test
    void testDollarTopicIsolation() {
        SubscriptionTree tree = new SubscriptionTree();
        tree.addSubscription("allHash", "#", 1);
        tree.addSubscription("allPlus", "+", 1);
        tree.addSubscription("plusHash", "+/#", 1);
        tree.addSubscription("plusMonitor", "+/monitor/Clients", 1);
        tree.addSubscription("sysHash", "$SYS/#", 2);
        tree.addSubscription("sysMonitorPlus", "$SYS/monitor/+", 1);
        tree.addSubscription("sysExact", "$SYS", 0);

        // "$SYS" must only match "$SYS/#" and "$SYS", never leading wildcards
        assertEquals(Map.of("sysHash", 2, "sysExact", 0), tree.match("$SYS"));

        // "$SYS/monitor/Clients" must only match "$SYS/#" and "$SYS/monitor/+"
        assertEquals(Map.of("sysHash", 2, "sysMonitorPlus", 1), tree.match("$SYS/monitor/Clients"));

        // "$SYS/broker/version" must only match "$SYS/#"
        assertEquals(Map.of("sysHash", 2), tree.match("$SYS/broker/version"));

        // "/$SYS" starts with '/', not '$', so leading '#' and '+/#' MUST match it
        Map<String, Integer> slashSys = tree.match("/$SYS");
        assertTrue(slashSys.containsKey("allHash"));
        assertTrue(slashSys.containsKey("plusHash"));
        assertFalse(slashSys.containsKey("sysHash"));
    }

    @Test
    void testNullAndEmptyInputs() {
        SubscriptionTree tree = new SubscriptionTree();
        tree.addSubscription("c1", "#", 1);
        tree.addSubscription("c2", "+", 1);

        assertTrue(tree.match(null).isEmpty());
        assertTrue(tree.match("").isEmpty());

        assertFalse(SubscriptionTree.topicMatches(null, "a/b"));
        assertFalse(SubscriptionTree.topicMatches("", "a/b"));
        assertFalse(SubscriptionTree.topicMatches("a/b", null));
        assertFalse(SubscriptionTree.topicMatches("a/b", ""));
        assertFalse(SubscriptionTree.topicMatches(null, null));
        assertFalse(SubscriptionTree.topicMatches("", ""));
    }

    @Test
    void testMaxQosMergingForSameClient() {
        SubscriptionTree tree = new SubscriptionTree();
        tree.addSubscription("c1", "sensors/#", 0);
        tree.addSubscription("c1", "sensors/+/temp", 2);
        tree.addSubscription("c1", "sensors/room1/temp", 1);

        assertEquals(Map.of("c1", 2), tree.match("sensors/room1/temp"));
    }

    @Test
    void testParityBetweenMatchAndTopicMatches() {
        String[] filters = {
                "#", "+", "+/+", "+/#", "/", "/+", "/#", "a", "a/", "a/#", "a/+",
                "a/b", "a/b/", "a/b/#", "a/b/+", "a/+/#", "a/+/c", "a/+/+",
                "$SYS", "$SYS/#", "$SYS/monitor/+", "+/monitor/Clients", "+/$SYS"
        };
        String[] topics = {
                "/", "/a", "/a/b", "/$SYS", "a", "a/", "a/b", "a/b/", "a/b/c",
                "a/b/c/d", "a/x/c", "b", "$SYS", "$SYS/", "$SYS/monitor/Clients",
                "$SYS/monitor/", "$SYS/broker/clients"
        };

        for (String filter : filters) {
            SubscriptionTree tree = new SubscriptionTree();
            tree.addSubscription("client", filter, 1);

            for (String topic : topics) {
                boolean treeMatched = tree.match(topic).containsKey("client");
                boolean staticMatched = SubscriptionTree.topicMatches(filter, topic);
                assertEquals(treeMatched, staticMatched,
                        () -> "Mismatch between match() and topicMatches() for filter='" + filter
                                + "', topic='" + topic + "'");
            }
        }
    }

    @Test
    void testTopicMatchesTrailingSlashSpecificCases() {
        assertTrue(SubscriptionTree.topicMatches("a/b/", "a/b/"));
        assertFalse(SubscriptionTree.topicMatches("a/b/", "a/b"));
        assertFalse(SubscriptionTree.topicMatches("a/b", "a/b/"));
        assertTrue(SubscriptionTree.topicMatches("a/b/#", "a/b"));
        assertTrue(SubscriptionTree.topicMatches("a/b/#", "a/b/"));
        assertTrue(SubscriptionTree.topicMatches("/", "/"));
        assertTrue(SubscriptionTree.topicMatches("/+", "/"));
        assertTrue(SubscriptionTree.topicMatches("/#", "/"));
        assertTrue(SubscriptionTree.topicMatches("+/+", "/"));
        assertFalse(SubscriptionTree.topicMatches("+", "/"));
        assertFalse(SubscriptionTree.topicMatches("#", "$SYS/broker"));
        assertFalse(SubscriptionTree.topicMatches("+/broker", "$SYS/broker"));
        assertTrue(SubscriptionTree.topicMatches("$SYS/#", "$SYS"));
        assertTrue(SubscriptionTree.topicMatches("$SYS/#", "$SYS/broker"));
    }

    @Test
    void testTriePruningOnRemoveSubscription() {
        SubscriptionTree tree = new SubscriptionTree();
        assertEquals(0, tree.nodeCount());

        tree.addSubscription("c1", "a/b/c/d", 1);
        assertEquals(4, tree.nodeCount());

        // Add sibling sharing prefix "a/b"
        tree.addSubscription("c2", "a/b/x", 1);
        assertEquals(5, tree.nodeCount());

        // Removing c1 prunes "c" and "d", keeping "a", "b", "x"
        tree.removeSubscription("c1", "a/b/c/d");
        assertEquals(3, tree.nodeCount());
        assertTrue(tree.match("a/b/c/d").isEmpty());
        assertEquals(Map.of("c2", 1), tree.match("a/b/x"));

        // Removing c2 prunes the remaining nodes down to 0
        tree.removeSubscription("c2", "a/b/x");
        assertEquals(0, tree.nodeCount());
        assertTrue(tree.match("a/b/x").isEmpty());

        // Removing non-existent subscription is a safe no-op
        tree.removeSubscription("c2", "a/b/x");
        assertEquals(0, tree.nodeCount());
    }

    @Test
    void testTriePruningKeepsNodeWithOtherSubscribers() {
        SubscriptionTree tree = new SubscriptionTree();
        tree.addSubscription("c1", "home/living/temp", 1);
        tree.addSubscription("c2", "home/living/temp", 2);
        assertEquals(3, tree.nodeCount());

        tree.removeSubscription("c1", "home/living/temp");
        assertEquals(3, tree.nodeCount());
        assertEquals(Map.of("c2", 2), tree.match("home/living/temp"));

        tree.removeSubscription("c2", "home/living/temp");
        assertEquals(0, tree.nodeCount());
    }

    @Test
    void testConcurrentAddAndRemoveDoesNotLoseSubscriptions() throws Exception {
        SubscriptionTree tree = new SubscriptionTree();
        int iterations = 1000;
        String sharedTopic = "tenant/device/telemetry/status";

        ExecutorService executor = Executors.newFixedThreadPool(4);
        CountDownLatch startLatch = new CountDownLatch(1);
        List<Future<?>> futures = new ArrayList<>();

        // Two threads churn temporary subscriptions on the same path
        for (int t = 0; t < 2; t++) {
            final String tempClient = "churn-" + t;
            futures.add(executor.submit(() -> {
                startLatch.await();
                for (int i = 0; i < iterations; i++) {
                    tree.addSubscription(tempClient, sharedTopic, 1);
                    tree.removeSubscription(tempClient, sharedTopic);
                }
                return null;
            }));
        }

        // Two threads repeatedly add persistent subscriptions that must never be lost by pruning
        for (int t = 0; t < 2; t++) {
            final int workerId = t;
            futures.add(executor.submit(() -> {
                startLatch.await();
                for (int i = 0; i < iterations; i++) {
                    String clientId = "persist-" + workerId + "-" + i;
                    tree.addSubscription(clientId, sharedTopic, 1);
                }
                return null;
            }));
        }

        startLatch.countDown();
        for (Future<?> f : futures) {
            f.get(15, TimeUnit.SECONDS);
        }
        executor.shutdownNow();

        Map<String, Integer> matched = tree.match(sharedTopic);
        for (int t = 0; t < 2; t++) {
            for (int i = 0; i < iterations; i++) {
                String clientId = "persist-" + t + "-" + i;
                assertTrue(matched.containsKey(clientId), "Lost subscription for " + clientId);
            }
        }

        // Clean up all persistent subscriptions and verify full pruning
        for (int t = 0; t < 2; t++) {
            for (int i = 0; i < iterations; i++) {
                tree.removeSubscription("persist-" + t + "-" + i, sharedTopic);
            }
        }
        assertEquals(0, tree.nodeCount());
    }
}
