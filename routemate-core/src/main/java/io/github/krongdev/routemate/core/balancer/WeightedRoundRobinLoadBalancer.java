package io.github.krongdev.routemate.core.balancer;

import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Weighted Round-Robin Load Balancer.
 * Each selection maps a shared counter onto the weights of the healthy keys
 * it is given, so the share of an unhealthy key is split by weight among the
 * others.
 * e.g. A(2), B(1) -> A, A, B, A, A, B, ...
 * A key without a configured weight, or with a weight below 1, has weight 1.
 * Supports dynamic updates via AtomicReference.
 */
public class WeightedRoundRobinLoadBalancer implements LoadBalancer {

    private final AtomicReference<Map<String, Integer>> weightsRef = new AtomicReference<>(Collections.emptyMap());
    private final AtomicLong counter = new AtomicLong();

    public WeightedRoundRobinLoadBalancer(Map<String, Integer> weights) {
        updateWeights(weights);
    }

    @Override
    public void updateWeights(Map<String, Integer> weights) {
        Map<String, Integer> replacement = new HashMap<>();
        if (weights != null) {
            weights.forEach((key, weight) -> {
                if (key == null) {
                    throw new IllegalArgumentException("Weight key must not be null");
                }
                if (weight == null) {
                    throw new IllegalArgumentException("Weight of key [" + key + "] must not be null");
                }
                replacement.put(key, weight);
            });
        }

        this.weightsRef.set(Collections.unmodifiableMap(replacement));
        this.counter.set(0); // reset on weight update
    }

    @Override
    public void setWeight(String key, int weight) {
        if (key == null) {
            throw new IllegalArgumentException("Weight key must not be null");
        }
        weightsRef.updateAndGet(current -> {
            Map<String, Integer> next = new HashMap<>(current);
            next.put(key, weight);
            return Collections.unmodifiableMap(next);
        });
    }

    @Override
    public void removeWeight(String key) {
        weightsRef.updateAndGet(current -> {
            if (!current.containsKey(key)) {
                return current;
            }
            Map<String, Integer> next = new HashMap<>(current);
            next.remove(key);
            return Collections.unmodifiableMap(next);
        });
    }

    @Override
    public String select(List<String> healthyKeys) {
        if (healthyKeys == null) {
            return null;
        }
        // Snapshot the keys and the weights once, so the total and the lookup agree.
        String[] keys = healthyKeys.toArray(new String[0]);
        if (keys.length == 0) {
            return null;
        }
        Map<String, Integer> weights = weightsRef.get();

        long totalWeight = 0;
        for (String key : keys) {
            totalWeight += weightOf(weights, key);
        }

        long position = Math.floorMod(counter.getAndIncrement(), totalWeight);
        for (String key : keys) {
            position -= weightOf(weights, key);
            if (position < 0) {
                return key;
            }
        }
        // Not reached: position is below totalWeight, the sum of the same weights.
        return keys[keys.length - 1];
    }

    private static int weightOf(Map<String, Integer> weights, String key) {
        Integer weight = weights.get(key);
        return weight == null || weight < 1 ? 1 : weight;
    }
}
