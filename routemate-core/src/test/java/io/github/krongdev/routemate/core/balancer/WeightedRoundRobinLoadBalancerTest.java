package io.github.krongdev.routemate.core.balancer;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

class WeightedRoundRobinLoadBalancerTest {

    @Test
    @DisplayName("Should respect weights in selection frequency")
    void testWeightedFreq() {
        Map<String, Integer> weights = new HashMap<>();
        weights.put("A", 3);
        weights.put("B", 1);

        WeightedRoundRobinLoadBalancer lb = new WeightedRoundRobinLoadBalancer(weights);
        List<String> keys = Arrays.asList("A", "B");

        Map<String, Integer> counts = new HashMap<>();
        counts.put("A", 0);
        counts.put("B", 0);

        // Cycle 4 times (total weight 4)
        for (int i = 0; i < 4; i++) {
            String selected = lb.select(keys);
            counts.put(selected, counts.get(selected) + 1);
        }

        // Should be exactly 3 As and 1 B
        assertEquals(3, counts.get("A"));
        assertEquals(1, counts.get("B"));
    }

    @Test
    @DisplayName("Should handle missing healthy keys gracefully")
    void testMissingHealthyKey() {
        Map<String, Integer> weights = new HashMap<>();
        weights.put("A", 3);
        weights.put("B", 1);

        WeightedRoundRobinLoadBalancer lb = new WeightedRoundRobinLoadBalancer(weights);

        // Only B is healthy
        List<String> keys = Arrays.asList("B");

        // Should always select B
        for (int i = 0; i < 10; i++) {
            assertEquals("B", lb.select(keys));
        }
    }

    @Test
    @DisplayName("Should default to weight 1 for invalid weights")
    void testInvalidWeights() {
        Map<String, Integer> weights = new HashMap<>();
        weights.put("A", 0); // Invalid, should be treated as 1
        weights.put("B", -5); // Invalid, should be treated as 1

        WeightedRoundRobinLoadBalancer lb = new WeightedRoundRobinLoadBalancer(weights);
        List<String> keys = Arrays.asList("A", "B");

        // Total weight effectively 2 (1 each)
        Map<String, Integer> counts = new HashMap<>();
        counts.put("A", 0);
        counts.put("B", 0);

        for (int i = 0; i < 2; i++) {
            String selected = lb.select(keys);
            counts.put(selected, counts.getOrDefault(selected, 0) + 1);
        }

        assertEquals(1, counts.get("A"));
        assertEquals(1, counts.get("B"));
    }

    @Test
    @DisplayName("Should detect dynamic weight updates")
    void testDynamicUpdates() {
        Map<String, Integer> weights = new HashMap<>();
        weights.put("A", 1);
        weights.put("B", 1);

        WeightedRoundRobinLoadBalancer lb = new WeightedRoundRobinLoadBalancer(weights);
        List<String> keys = Arrays.asList("A", "B");

        // Initial: 50/50
        // ... verified by testWeightedFreq

        // Dynamic Update: A=10, B=0 (should be 1)
        Map<String, Integer> newWeights = new HashMap<>();
        newWeights.put("A", 9);
        newWeights.put("B", 1);

        lb.updateWeights(newWeights);

        // Cycle 10 times. A(9), B(1) -> Total 10.
        // Expect 9 A's and 1 B.
        Map<String, Integer> counts = new HashMap<>();
        counts.put("A", 0);
        counts.put("B", 0);

        for (int i = 0; i < 10; i++) {
            String selected = lb.select(keys);
            counts.put(selected, counts.get(selected) + 1);
        }

        assertEquals(9, counts.get("A"));
        assertEquals(1, counts.get("B"));
    }

    @Test
    @DisplayName("Should split selections by weight across all healthy keys")
    void distributesByWeightAcrossHealthyKeys() {
        WeightedRoundRobinLoadBalancer lb = new WeightedRoundRobinLoadBalancer(Map.of("A", 3, "B", 1, "C", 1));

        assertEquals(Map.of("A", 300, "B", 100, "C", 100), countSelections(lb, List.of("A", "B", "C"), 500));
    }

    @Test
    @DisplayName("Should split selections by the weights of the healthy keys only")
    void distributesByWeightsOfHealthyKeysOnly() {
        WeightedRoundRobinLoadBalancer lb = new WeightedRoundRobinLoadBalancer(Map.of("A", 3, "B", 1, "C", 1));

        assertEquals(Map.of("B", 250, "C", 250), countSelections(lb, List.of("B", "C"), 500));
    }

    @Test
    @DisplayName("Should give a healthy key without a configured weight the weight 1")
    void healthyKeyWithoutWeightHasWeightOne() {
        WeightedRoundRobinLoadBalancer lb = new WeightedRoundRobinLoadBalancer(Map.of("A", 2));

        assertEquals(Map.of("A", 200, "D", 100), countSelections(lb, List.of("A", "D"), 300));
    }

    @Test
    @DisplayName("Should select without error when the total weight exceeds Integer.MAX_VALUE")
    void selectsWhenTotalWeightExceedsIntegerMax() {
        WeightedRoundRobinLoadBalancer lb = new WeightedRoundRobinLoadBalancer(
                Map.of("A", Integer.MAX_VALUE, "B", Integer.MAX_VALUE));
        List<String> keys = List.of("A", "B");

        for (int i = 0; i < 10; i++) {
            String selected = lb.select(keys);
            assertTrue(keys.contains(selected), "selected " + selected);
        }
    }

    @Test
    @DisplayName("Should select without error when the total weight is exactly 2^32")
    void selectsWhenTotalWeightIsTwoToThe32() {
        // An int sum of these weights wraps to 0
        WeightedRoundRobinLoadBalancer lb = new WeightedRoundRobinLoadBalancer(
                Map.of("A", Integer.MAX_VALUE, "B", Integer.MAX_VALUE, "C", 2));
        List<String> keys = List.of("A", "B", "C");

        for (int i = 0; i < 10; i++) {
            String selected = assertDoesNotThrow(() -> lb.select(keys));
            assertTrue(keys.contains(selected), "selected " + selected);
        }
    }

    @Test
    @DisplayName("Should reject a weight map with a null key or value and keep the previous weights")
    void rejectsNullEntriesAndKeepsPreviousWeights() {
        WeightedRoundRobinLoadBalancer lb = new WeightedRoundRobinLoadBalancer(Map.of("A", 3, "B", 1));

        Map<String, Integer> nullValue = new HashMap<>();
        nullValue.put("A", null);
        nullValue.put("B", 5);
        IllegalArgumentException valueError = assertThrows(IllegalArgumentException.class,
                () -> lb.updateWeights(nullValue));
        assertTrue(valueError.getMessage().contains("A"), valueError.getMessage());

        Map<String, Integer> nullKey = new HashMap<>();
        nullKey.put(null, 2);
        nullKey.put("B", 5);
        assertThrows(IllegalArgumentException.class, () -> lb.updateWeights(nullKey));

        assertEquals(Map.of("A", 300, "B", 100), countSelections(lb, List.of("A", "B"), 400));
    }

    @Test
    @DisplayName("setWeight and removeWeight change one key and keep the weights of the others")
    void setWeightAndRemoveWeightChangeOnlyOneKey() {
        WeightedRoundRobinLoadBalancer lb = new WeightedRoundRobinLoadBalancer(Map.of("A", 3, "B", 1));
        List<String> keys = List.of("A", "B", "C");

        lb.setWeight("C", 2);
        assertEquals(Map.of("A", 300, "B", 100, "C", 200), countSelections(lb, keys, 600));

        lb.removeWeight("A");
        assertEquals(Map.of("A", 100, "B", 100, "C", 200), countSelections(lb, keys, 400));

        assertThrows(IllegalArgumentException.class, () -> lb.setWeight(null, 1));
    }

    @Test
    @DisplayName("Should keep the weight ratio when many threads select at once")
    void keepsRatioUnderConcurrentSelection() throws Exception {
        WeightedRoundRobinLoadBalancer lb = new WeightedRoundRobinLoadBalancer(Map.of("A", 3, "B", 1, "C", 1));
        List<String> keys = List.of("A", "B", "C");
        int threads = 8;
        int selectionsPerThread = 1_000;
        Map<String, Integer> counts = new ConcurrentHashMap<>();
        CountDownLatch start = new CountDownLatch(1);
        ExecutorService executor = Executors.newFixedThreadPool(threads);
        try {
            List<Future<?>> futures = new ArrayList<>();
            for (int t = 0; t < threads; t++) {
                futures.add(executor.submit(() -> {
                    start.await();
                    for (int i = 0; i < selectionsPerThread; i++) {
                        counts.merge(lb.select(keys), 1, Integer::sum);
                    }
                    return null;
                }));
            }
            start.countDown();
            for (Future<?> future : futures) {
                future.get(10, TimeUnit.SECONDS);
            }
        } finally {
            executor.shutdownNow();
        }

        // 8000 selections are a multiple of the total weight 5, so the split is exact.
        assertEquals(Map.of("A", 4800, "B", 1600, "C", 1600), counts);
    }

    private static Map<String, Integer> countSelections(LoadBalancer lb, List<String> healthyKeys, int times) {
        Map<String, Integer> counts = new HashMap<>();
        for (int i = 0; i < times; i++) {
            counts.merge(lb.select(healthyKeys), 1, Integer::sum);
        }
        return counts;
    }
}
