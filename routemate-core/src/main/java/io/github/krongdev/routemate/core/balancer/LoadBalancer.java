package io.github.krongdev.routemate.core.balancer;

import java.util.List;
import java.util.Map;

public interface LoadBalancer {
    /**
     * Select a data source key from the list of healthy candidates.
     *
     * @param keys List of available healthy Read Replica keys.
     * @return Selected key, or null if list is empty.
     */
    String select(List<String> keys);

    /**
     * Replace the whole weights configuration of the load balancer.
     * Keys that are not in {@code weights} lose their configured weight.
     *
     * @param weights map of datasource keys to their weights
     */
    default void updateWeights(Map<String, Integer> weights) {
        // Default no-op
    }

    /**
     * Set the weight of one key. The weights of other keys are not changed.
     * <p>
     * The default implementation calls {@code updateWeights(Map.of(key, weight))},
     * which is the call a load balancer received for a key added at runtime before
     * this method existed. Override it if {@link #updateWeights(Map)} replaces the
     * whole configuration.
     *
     * @param key    datasource key
     * @param weight weight of the key
     */
    default void setWeight(String key, int weight) {
        updateWeights(Map.of(key, weight));
    }

    /**
     * Forget the weight of one key. The weights of other keys are not changed.
     * <p>
     * The default implementation does nothing.
     *
     * @param key datasource key
     */
    default void removeWeight(String key) {
        // Default no-op
    }
}
