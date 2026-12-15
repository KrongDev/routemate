package io.github.krongdev.routemate.core.routing;

import lombok.Getter;
import lombok.Setter;
import org.springframework.jdbc.datasource.lookup.AbstractRoutingDataSource;

import javax.sql.DataSource;
import java.sql.SQLException;
import java.util.Map;
import java.util.List;
import java.util.ArrayList;
import java.util.ArrayDeque;
import java.util.Collections;
import java.util.Deque;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.aop.TargetSource;
import org.springframework.aop.framework.Advised;

import io.github.krongdev.routemate.core.balancer.LoadBalancer;
import io.github.krongdev.routemate.core.balancer.RoundRobinLoadBalancer;

/**
 * Dynamic DataSource router.
 * Routes to the target DataSource based on the current RoutingContext.
 */
public class DataSourceRouter extends AbstractRoutingDataSource {

    private static final Logger log = LoggerFactory.getLogger(DataSourceRouter.class);
    private static final int MAX_WRITE_PROXY_DEPTH = 8;
    private final DataSource writeDataSource;
    @Getter
    private final Map<String, DataSource> readDataSources = new ConcurrentHashMap<>();

    // Safe to return COWAL
    @Getter
    private final List<String> readDataSourceKeys = new CopyOnWriteArrayList<>();
    private final Set<String> unhealthyKeys = ConcurrentHashMap.newKeySet();
    @Setter
    private LoadBalancer loadBalancer;

    public DataSourceRouter(DataSource writeDataSource, LoadBalancer loadBalancer) {
        this.writeDataSource = writeDataSource;
        this.loadBalancer = loadBalancer != null ? loadBalancer : new RoundRobinLoadBalancer();
        refreshRouting();
    }

    @Override
    protected Object determineCurrentLookupKey() {
        String key = RoutingContext.get();
        if (RoutingContext.READ.equals(key)) {
            // Use snapshot for safety (CopyOnWriteArrayList iterator is safe)
            List<String> healthyKeys = new ArrayList<>();
            for (String k : readDataSourceKeys) {
                if (!unhealthyKeys.contains(k)) {
                    healthyKeys.add(k);
                }
            }

            if (healthyKeys.isEmpty()) {
                log.warn("No healthy read replicas available. Falling back to WRITE DataSource.");
                return "WRITE";
            }

            // Delegate availability logic to LoadBalancer
            return loadBalancer.select(healthyKeys);
        }
        return "WRITE";
    }

    public synchronized void setReadDataSources(Map<String, DataSource> readDataSources) {
        // Read the caller's map once, so the entries that are validated are the entries that are applied
        Map<String, DataSource> replicas = readDataSources != null
                ? new LinkedHashMap<>(readDataSources)
                : new LinkedHashMap<>();
        replicas.forEach(DataSourceRouter::validateReadDataSource);
        this.readDataSources.clear();
        this.readDataSourceKeys.clear();
        this.readDataSources.putAll(replicas);
        this.readDataSourceKeys.addAll(replicas.keySet());
        refreshRouting();
    }

    public DataSource getDataSource(String key) {
        if ("WRITE".equals(key)) {
            return writeDataSource;
        }
        return readDataSources.get(key);
    }

    // Health Check Management
    public void markUnhealthy(String key) {
        if (unhealthyKeys.add(key)) {
            log.warn("Marking DataSource [{}] as UNHEALTHY", key);
        }
    }

    public void markHealthy(String key) {
        if (unhealthyKeys.remove(key)) {
            log.info("Marking DataSource [{}] as HEALTHY", key);
        }
    }

    // Dynamic Management
    // Weights are delegated to LoadBalancer

    public synchronized void addReadDataSource(String key, DataSource dataSource, int weight) {
        validateReadDataSource(key, dataSource);
        if (readDataSources.containsKey(key) || readDataSourceKeys.contains(key)) {
            throw new IllegalStateException("Read DataSource key [" + key + "] is already registered");
        }
        log.info("Adding Read DataSource [{}] with weight [{}]", key, weight);
        // A health verdict left for this key by an earlier registration must not exclude the new DataSource
        this.unhealthyKeys.remove(key);

        // Set the weight of the new key only, before reads can be routed to it.
        // If the LoadBalancer rejects it, nothing has been published yet.
        if (loadBalancer != null) {
            loadBalancer.setWeight(key, weight);
        }

        try {
            this.readDataSources.put(key, dataSource);
            this.readDataSourceKeys.add(key);
            refreshRouting();
        } catch (RuntimeException e) {
            // Undo the registration: the caller closes the pool when this method fails.
            // Every step runs even if an earlier one fails; the first exception is the one that is thrown.
            this.readDataSources.remove(key);
            this.readDataSourceKeys.remove(key);
            try {
                refreshRouting();
            } catch (RuntimeException later) {
                suppressUnlessSame(e, later);
            }
            if (loadBalancer != null) {
                try {
                    loadBalancer.removeWeight(key);
                } catch (RuntimeException later) {
                    suppressUnlessSame(e, later);
                }
            }
            this.unhealthyKeys.remove(key);
            throw e;
        }
    }

    /** Throwable.addSuppressed rejects the exception itself, which would hide the original exception. */
    private static void suppressUnlessSame(Throwable original, Throwable later) {
        if (later != original) {
            original.addSuppressed(later);
        }
    }

    public synchronized void removeReadDataSource(String key) {
        log.info("Removing Read DataSource [{}]", key);
        DataSource ds = this.readDataSources.remove(key);
        boolean listed = this.readDataSourceKeys.remove(key);
        this.unhealthyKeys.remove(key);
        if (ds == null && !listed) {
            return;
        }

        // Take the replica out of routing before forgetting its weight and closing its pool
        refreshRouting();
        try {
            if (loadBalancer != null) {
                loadBalancer.removeWeight(key);
            }
        } finally {
            // The router owns closing a removed replica: once, whether or not removeWeight threw.
            // AutoCloseable covers HikariDataSource and java.io.Closeable.
            if (ds instanceof AutoCloseable closeable) {
                closeUnlessStillInUse(key, ds, closeable);
            }
        }
    }

    private void closeUnlessStillInUse(String key, DataSource removed, AutoCloseable closeable) {
        boolean inUse;
        try {
            inUse = isRegisteredUnderAnotherKey(removed) || isWriteDataSourceOrItsTarget(removed);
        } catch (Exception e) {
            // isWriteDataSourceOrItsTarget has already restored the interrupt flag if a lookup was interrupted.
            // The write DataSource could not be resolved, so the removed DataSource may still be its target.
            // The exception type only: its message can carry the JDBC URL or credentials.
            log.warn("Not closing removed Read DataSource [{}]: the write DataSource could not be resolved: {}",
                    key, e.getClass().getName());
            return;
        }
        if (inUse) {
            log.info("Not closing removed Read DataSource [{}]: it is still in use", key);
            return;
        }
        try {
            closeable.close();
        } catch (Exception e) {
            if (e instanceof InterruptedException) {
                Thread.currentThread().interrupt();
            }
            // The exception type only: its message can carry the JDBC URL or credentials
            log.warn("Error closing DataSource [{}]: {}", key, e.getClass().getName());
        }
    }

    private boolean isRegisteredUnderAnotherKey(DataSource removed) {
        for (DataSource registered : readDataSources.values()) {
            if (registered == removed) {
                return true;
            }
        }
        return false;
    }

    /**
     * Whether the removed DataSource is the write DataSource or the target of one of its nested AOP proxies.
     * Every target borrowed from a {@link TargetSource}, static or not, is kept until the walk ends and then
     * released innermost first, because returning an outer target can change what the inner layers resolve to.
     * Every release is attempted, whatever the walk or an earlier release threw. If a lookup or a release was
     * interrupted, also when a callback wrapped the {@link InterruptedException} as a cause or a suppressed
     * exception, the interrupt flag is restored before this method returns or throws.
     *
     * @throws Exception if a layer cannot be resolved or released, or the proxies are nested more than
     *                   {@value #MAX_WRITE_PROXY_DEPTH} layers deep. The first {@link Error} wins, then the
     *                   walk's failure, then the first release failure; the others are suppressed. An
     *                   {@code Error} is thrown as is.
     */
    private boolean isWriteDataSourceOrItsTarget(DataSource removed) throws Exception {
        if (removed == writeDataSource) {
            return true;
        }
        List<TargetSource> borrowedFrom = new ArrayList<>();
        List<Object> borrowed = new ArrayList<>();
        boolean found = false;
        // The walk's failure first, then the release failures in release order
        List<Throwable> failures = new ArrayList<>();
        try {
            found = walkWriteProxies(removed, borrowedFrom, borrowed);
        } catch (Throwable t) {
            failures.add(t);
        }
        failures.addAll(releaseInnermostFirst(borrowedFrom, borrowed));

        if (containsInterruption(failures)) {
            Thread.currentThread().interrupt();
        }
        if (failures.isEmpty()) {
            return found;
        }

        Throwable failure = failures.get(0);
        for (Throwable candidate : failures) {
            if (candidate instanceof Error) {
                failure = candidate;
                break;
            }
        }
        for (Throwable other : failures) {
            suppressUnlessSame(failure, other);
        }
        if (failure instanceof Error error) {
            throw error;
        }
        if (failure instanceof Exception exception) {
            throw exception;
        }
        throw new IllegalStateException("Unexpected throwable while resolving the write DataSource", failure);
    }

    /**
     * Whether any of the failures is an {@link InterruptedException} or has one among its causes and suppressed
     * exceptions, searched through both. Each throwable is visited once, so a cyclic graph ends.
     */
    private static boolean containsInterruption(List<Throwable> failures) {
        Set<Throwable> visited = Collections.newSetFromMap(new IdentityHashMap<>());
        Deque<Throwable> pending = new ArrayDeque<>(failures);
        while (!pending.isEmpty()) {
            Throwable current = pending.pop();
            if (!visited.add(current)) {
                continue;
            }
            if (current instanceof InterruptedException) {
                return true;
            }
            if (current.getCause() != null) {
                pending.push(current.getCause());
            }
            for (Throwable suppressed : current.getSuppressed()) {
                pending.push(suppressed);
            }
        }
        return false;
    }

    /** Walks the write DataSource's proxies, recording each borrowed target, until it finds the removed one. */
    private boolean walkWriteProxies(DataSource removed, List<TargetSource> borrowedFrom, List<Object> borrowed)
            throws Exception {
        TargetSource targetSource = writeDataSource instanceof Advised advised ? advised.getTargetSource() : null;
        for (int depth = 0; targetSource != null; depth++) {
            if (depth == MAX_WRITE_PROXY_DEPTH) {
                throw new IllegalStateException(
                        "The write DataSource is nested in more than " + MAX_WRITE_PROXY_DEPTH + " proxies");
            }
            Object target = targetSource.getTarget();
            borrowedFrom.add(targetSource);
            borrowed.add(target);
            if (target == removed) {
                return true;
            }
            targetSource = target instanceof Advised advised ? advised.getTargetSource() : null;
        }
        return false;
    }

    /** Releases every borrowed target, innermost first; a failing release, even an Error, does not stop the others. */
    private static List<Throwable> releaseInnermostFirst(List<TargetSource> borrowedFrom, List<Object> borrowed) {
        List<Throwable> failures = new ArrayList<>();
        for (int i = borrowed.size() - 1; i >= 0; i--) {
            try {
                borrowedFrom.get(i).releaseTarget(borrowed.get(i));
            } catch (Throwable t) {
                failures.add(t);
            }
        }
        return failures;
    }

    private static void validateReadDataSource(String key, DataSource dataSource) {
        if (isBlankKey(key)) {
            throw new IllegalArgumentException("Read DataSource key must not be blank: [" + key + "]");
        }
        if (RoutingContext.WRITE.equals(key)) {
            throw new IllegalArgumentException(
                    "Read DataSource key [" + key + "] is reserved for the write DataSource");
        }
        if (dataSource == null) {
            throw new IllegalArgumentException("Read DataSource [" + key + "] must not be null");
        }
    }

    /** A key is blank when it is null or every code point is whitespace, a space character or a control character. */
    private static boolean isBlankKey(String key) {
        return key == null || key.codePoints().allMatch(codePoint -> Character.isWhitespace(codePoint)
                || Character.isSpaceChar(codePoint)
                || Character.isISOControl(codePoint));
    }

    private void refreshRouting() {
        Map<Object, Object> targetDataSources = new HashMap<>(readDataSources);
        // The write key always resolves to the write DataSource, whatever the replica map holds.
        targetDataSources.remove(RoutingContext.WRITE);
        if (writeDataSource != null) {
            targetDataSources.put(RoutingContext.WRITE, writeDataSource);
        }

        super.setTargetDataSources(targetDataSources);
        if (writeDataSource != null) {
            super.setDefaultTargetDataSource(writeDataSource);
        }
        super.afterPropertiesSet();
    }

    public synchronized void updateWeights(Map<String, Integer> newWeights) {
        if (loadBalancer != null) {
            loadBalancer.updateWeights(newWeights);
        }
    }

    @Override
    public boolean isWrapperFor(Class<?> iface) throws SQLException {
        if (iface.isInstance(this)) {
            return true;
        }

        DataSource target = unwrapTarget(writeDataSource);

        if (target == this) {
            return false;
        }

        return target.isWrapperFor(iface);
    }

    @Override
    public <T> T unwrap(Class<T> iface) throws SQLException {
        if (iface.isInstance(this)) {
            return iface.cast(this);
        }

        DataSource target = unwrapTarget(writeDataSource);

        if (target == this) {
            throw new SQLException("Cannot unwrap to " + iface);
        }

        return target.unwrap(iface);
    }

    private DataSource unwrapTarget(DataSource ds) {
        if (ds instanceof org.springframework.aop.framework.Advised advised) {
            try {
                Object target = advised.getTargetSource().getTarget();
                if (target instanceof DataSource) {
                    return (DataSource) target;
                }
            } catch (Exception e) {
                // ignore and fallback
                log.warn("Error unwrapping DataSource [{}]", ds, e);
            }
        }
        return ds;
    }

}
