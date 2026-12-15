package io.github.krongdev.routemate.core.routing;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import io.github.krongdev.routemate.core.balancer.LoadBalancer;
import io.github.krongdev.routemate.core.balancer.RoundRobinLoadBalancer;
import io.github.krongdev.routemate.core.balancer.WeightedRoundRobinLoadBalancer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import org.springframework.aop.TargetSource;
import org.springframework.aop.framework.ProxyFactory;
import org.springframework.aop.target.HotSwappableTargetSource;
import org.springframework.aop.target.SingletonTargetSource;

import javax.sql.DataSource;
import java.io.Closeable;
import java.io.IOException;
import java.time.Duration;
import java.util.AbstractMap;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.CALLS_REAL_METHODS;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.withSettings;

class DataSourceRouterTest {

    private static final String MARKER = "routemate-marker";

    private DataSourceRouter router;
    private DataSource writeDataSource;
    private DataSource readDataSource1;
    private DataSource readDataSource2;

    @AfterEach
    void tearDown() {
        RoutingContext.clear();
    }

    @BeforeEach
    void setUp() {
        writeDataSource = mock(DataSource.class);
        readDataSource1 = mock(DataSource.class);
        readDataSource2 = mock(DataSource.class);

        Map<String, DataSource> readDataSources = new HashMap<>();
        readDataSources.put("read1", readDataSource1);
        readDataSources.put("read2", readDataSource2);

        // Constructor Injection
        router = new DataSourceRouter(writeDataSource, new RoundRobinLoadBalancer());
        router.setReadDataSources(readDataSources);
    }

    @Test
    void testWriteRouting() {
        RoutingContext.clear();
        Object key = router.determineCurrentLookupKey();
        assertEquals("WRITE", key);
    }

    @Test
    void testReadRouting() {
        RoutingContext.set(RoutingContext.READ);
        Object key = router.determineCurrentLookupKey();
        assertTrue(key.equals("read1") || key.equals("read2"));
    }

    @Test
    void testFallbackToWrite() {
        // No Read Data Sources
        DataSourceRouter emptyRouter = new DataSourceRouter(writeDataSource, new RoundRobinLoadBalancer());
        RoutingContext.set(RoutingContext.READ);
        Object key = emptyRouter.determineCurrentLookupKey();
        assertEquals("WRITE", key);
    }

    @Test
    @DisplayName("setReadDataSources rejects a replica named WRITE and keeps the previous state")
    void setReadDataSourcesRejectsWriteKey() {
        Map<String, DataSource> replicas = new HashMap<>();
        replicas.put("read3", mock(DataSource.class));
        replicas.put(RoutingContext.WRITE, mock(DataSource.class));

        assertThatThrownBy(() -> router.setReadDataSources(replicas))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining(RoutingContext.WRITE);

        assertThat(router.getResolvedDataSources().get(RoutingContext.WRITE)).isSameAs(writeDataSource);
        assertInitialReplicasUnchanged();
    }

    @Test
    @DisplayName("setReadDataSources rejects a null DataSource and keeps the previous state")
    void setReadDataSourcesRejectsNullDataSource() {
        Map<String, DataSource> replicas = new HashMap<>();
        replicas.put("read3", mock(DataSource.class));
        replicas.put("read4", null);

        assertThatThrownBy(() -> router.setReadDataSources(replicas))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("read4");

        assertInitialReplicasUnchanged();
    }

    @Test
    @DisplayName("setReadDataSources(null) removes every replica")
    void setReadDataSourcesWithNullClearsReplicas() {
        router.setReadDataSources(null);

        assertThat(router.getReadDataSources()).isEmpty();
        assertThat(router.getReadDataSourceKeys()).isEmpty();
        assertThat(router.getResolvedDataSources()).isEqualTo(Map.of(RoutingContext.WRITE, writeDataSource));
    }

    @Test
    @DisplayName("addReadDataSource rejects the WRITE key and keeps the previous state")
    void addReadDataSourceRejectsWriteKey() {
        assertThatThrownBy(() -> router.addReadDataSource(RoutingContext.WRITE, mock(DataSource.class), 1))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining(RoutingContext.WRITE);

        assertInitialReplicasUnchanged();
    }

    @Test
    @DisplayName("addReadDataSource rejects a null or blank key and keeps the previous state")
    void addReadDataSourceRejectsBlankKey() {
        for (String key : new String[] { null, "", "   " }) {
            assertThatThrownBy(() -> router.addReadDataSource(key, mock(DataSource.class), 1))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessage("Read DataSource key must not be blank: [" + key + "]");
        }

        assertInitialReplicasUnchanged();
    }

    @Test
    @DisplayName("addReadDataSource rejects a null DataSource and keeps the previous state")
    void addReadDataSourceRejectsNullDataSource() {
        assertThatThrownBy(() -> router.addReadDataSource("read3", null, 1))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("read3");

        assertInitialReplicasUnchanged();
    }

    @Test
    @DisplayName("addReadDataSource accepts a replica named READ")
    void addReadDataSourceAcceptsReadKey() {
        DataSource replica = mock(DataSource.class);

        router.addReadDataSource(RoutingContext.READ, replica, 1);

        assertThat(router.getReadDataSourceKeys()).contains(RoutingContext.READ);
        assertThat(router.getResolvedDataSources().get(RoutingContext.READ)).isSameAs(replica);
        assertThat(router.getResolvedDataSources().get(RoutingContext.WRITE)).isSameAs(writeDataSource);
    }

    @Test
    @DisplayName("WRITE resolves to the write DataSource even if the replica map holds a WRITE entry")
    void writeKeyResolvesToWriteDataSourceWhenReplicaMapIsModifiedDirectly() {
        router.getReadDataSources().put(RoutingContext.WRITE, mock(DataSource.class));

        router.addReadDataSource("read3", mock(DataSource.class), 1);

        assertThat(router.getResolvedDataSources().get(RoutingContext.WRITE)).isSameAs(writeDataSource);
    }

    @Test
    @DisplayName("addReadDataSource rejects a key that is already registered and keeps the first DataSource")
    void addReadDataSourceRejectsDuplicateKey() {
        assertThatThrownBy(() -> router.addReadDataSource("read1", mock(DataSource.class), 1))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("read1");

        assertThat(router.getReadDataSourceKeys()).containsOnlyOnce("read1");
        assertThat(router.getDataSource("read1")).isSameAs(readDataSource1);
        assertInitialReplicasUnchanged();
    }

    @Test
    @DisplayName("Adding a replica at runtime keeps the weights of the existing replicas")
    void addReadDataSourceKeepsExistingWeights() {
        DataSourceRouter weighted = weightedRouterWithS1AndS2();

        weighted.addReadDataSource("s3", mock(DataSource.class), 1);

        assertThat(countReads(weighted, 400)).isEqualTo(Map.of("s1", 100, "s2", 200, "s3", 100));
    }

    @Test
    @DisplayName("Removing a replica forgets its weight and keeps the weights of the other replicas")
    void removeReadDataSourceForgetsOnlyItsWeight() {
        DataSourceRouter weighted = weightedRouterWithS1AndS2();
        weighted.addReadDataSource("s3", mock(DataSource.class), 1);

        weighted.removeReadDataSource("s2");
        assertThat(countReads(weighted, 200)).isEqualTo(Map.of("s1", 100, "s3", 100));

        weighted.addReadDataSource("s2", mock(DataSource.class), 1);
        assertThat(countReads(weighted, 300)).isEqualTo(Map.of("s1", 100, "s2", 100, "s3", 100));
    }

    @Test
    @DisplayName("removeReadDataSource takes the replica out of routing before closing its pool")
    void removeReadDataSourceStopsRoutingBeforeClosingPool() throws Exception {
        DataSource closeable = mock(DataSource.class, withSettings().extraInterfaces(Closeable.class));
        router.addReadDataSource("read3", closeable, 1);
        List<Boolean> routedWhenClosed = new ArrayList<>();
        doAnswer(invocation -> {
            routedWhenClosed.add(router.getResolvedDataSources().containsKey("read3"));
            return null;
        }).when((Closeable) closeable).close();

        router.removeReadDataSource("read3");

        assertThat(routedWhenClosed).containsExactly(false);
    }

    @Test
    @DisplayName("removeReadDataSource forgets the weight after the replica leaves routing and before its pool is closed")
    void removeReadDataSourceForgetsWeightBetweenRoutingAndClose() throws Exception {
        LoadBalancer balancer = mock(LoadBalancer.class);
        router.setLoadBalancer(balancer);
        DataSource closeable = mock(DataSource.class, withSettings().extraInterfaces(Closeable.class));
        router.addReadDataSource("read3", closeable, 1);
        List<String> events = new ArrayList<>();
        doAnswer(invocation -> {
            events.add("removeWeight, routed=" + router.getResolvedDataSources().containsKey("read3"));
            return null;
        }).when(balancer).removeWeight("read3");
        doAnswer(invocation -> {
            events.add("close");
            return null;
        }).when((Closeable) closeable).close();

        router.removeReadDataSource("read3");

        assertThat(events).containsExactly("removeWeight, routed=false", "close");
    }

    @Test
    @DisplayName("removeReadDataSource with an unknown key changes nothing")
    void removeReadDataSourceWithUnknownKeyChangesNothing() {
        LoadBalancer balancer = mock(LoadBalancer.class);
        router.setLoadBalancer(balancer);

        assertThatCode(() -> router.removeReadDataSource("missing")).doesNotThrowAnyException();

        verify(balancer, never()).removeWeight(any());
        assertInitialReplicasUnchanged();
    }

    @Test
    @DisplayName("addReadDataSource rolls back the registration when the load balancer rejects the weight")
    void addReadDataSourceRollsBackWhenSetWeightFails() {
        LoadBalancer balancer = mock(LoadBalancer.class);
        doThrow(new IllegalStateException("weight rejected")).when(balancer).setWeight("read3", 1);
        router.setLoadBalancer(balancer);

        assertThatThrownBy(() -> router.addReadDataSource("read3", mock(DataSource.class), 1))
                .isInstanceOf(IllegalStateException.class)
                .hasMessage("weight rejected");

        assertThat(router.getReadDataSourceKeys()).doesNotContain("read3");
        assertThat(router.getReadDataSources()).doesNotContainKey("read3");
        assertThat(router.getResolvedDataSources()).doesNotContainKey("read3");
        assertInitialReplicasUnchanged();
    }

    @Test
    @DisplayName("A LoadBalancer that does not override setWeight receives updateWeights with the added key only")
    void customLoadBalancerReceivesSingleKeyUpdateOnAdd() {
        LoadBalancer custom = mock(LoadBalancer.class, CALLS_REAL_METHODS);
        router.setLoadBalancer(custom);

        router.addReadDataSource("read3", mock(DataSource.class), 4);
        router.removeReadDataSource("read3");

        verify(custom).updateWeights(Map.of("read3", 4));
        verify(custom).removeWeight("read3");
        verify(custom, times(1)).updateWeights(any());
    }

    @Test
    @DisplayName("Concurrent addReadDataSource calls with distinct keys register every key once")
    void concurrentAddReadDataSourceRegistersEveryKeyOnce() throws Exception {
        int threads = 8;
        int keysPerThread = 25;
        Map<String, DataSource> added = new HashMap<>();
        for (int t = 0; t < threads; t++) {
            for (int i = 0; i < keysPerThread; i++) {
                added.put("replica-" + t + "-" + i, mock(DataSource.class));
            }
        }
        CountDownLatch start = new CountDownLatch(1);
        ExecutorService executor = Executors.newFixedThreadPool(threads);
        try {
            List<Future<?>> futures = new ArrayList<>();
            for (int t = 0; t < threads; t++) {
                String prefix = "replica-" + t + "-";
                futures.add(executor.submit(() -> {
                    start.await();
                    for (int i = 0; i < keysPerThread; i++) {
                        router.addReadDataSource(prefix + i, added.get(prefix + i), 1);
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

        Map<String, DataSource> expected = new HashMap<>(added);
        expected.put("read1", readDataSource1);
        expected.put("read2", readDataSource2);
        assertThat(router.getReadDataSourceKeys()).containsExactlyInAnyOrderElementsOf(expected.keySet());
        assertThat(router.getReadDataSources()).isEqualTo(expected);
        Map<Object, DataSource> expectedTargets = new HashMap<>(expected);
        expectedTargets.put(RoutingContext.WRITE, writeDataSource);
        assertThat(router.getResolvedDataSources()).isEqualTo(expectedTargets);
    }

    @Test
    @DisplayName("addReadDataSource sets the weight before the replica becomes routable")
    void addReadDataSourceSetsWeightBeforeReplicaIsRoutable() {
        LoadBalancer balancer = mock(LoadBalancer.class);
        List<String> stateWhenWeightSet = new ArrayList<>();
        doAnswer(invocation -> {
            stateWhenWeightSet.add("resolved=" + router.getResolvedDataSources().containsKey("read3")
                    + ", listed=" + router.getReadDataSourceKeys().contains("read3"));
            return null;
        }).when(balancer).setWeight("read3", 2);
        router.setLoadBalancer(balancer);
        DataSource replica = mock(DataSource.class);

        router.addReadDataSource("read3", replica, 2);

        assertThat(stateWhenWeightSet).containsExactly("resolved=false, listed=false");
        assertThat(router.getResolvedDataSources().get("read3")).isSameAs(replica);
    }

    @Test
    @DisplayName("addReadDataSource clears an unhealthy mark left for the same key")
    void addReadDataSourceClearsStaleUnhealthyMark() {
        DataSourceRouter fresh = new DataSourceRouter(writeDataSource, new RoundRobinLoadBalancer());
        fresh.markUnhealthy("r1");

        fresh.addReadDataSource("r1", mock(DataSource.class), 1);

        RoutingContext.set(RoutingContext.READ);
        assertThat(fresh.determineCurrentLookupKey()).isEqualTo("r1");
    }

    @Test
    @DisplayName("addReadDataSource undoes the registration and the weight when publishing the replica fails")
    void addReadDataSourceRollsBackWhenPublishingFails() {
        DataSource rejected = mock(DataSource.class);
        LoadBalancer balancer = mock(LoadBalancer.class);
        doThrow(new IllegalStateException("removeWeight failed")).when(balancer).removeWeight("read3");
        DataSourceRouter failing = new DataSourceRouter(writeDataSource, balancer) {
            @Override
            protected DataSource resolveSpecifiedDataSource(Object dataSource) {
                if (dataSource == rejected) {
                    // A health check marks the key while the replica is being published
                    markUnhealthy("read3");
                    throw new IllegalStateException("cannot resolve");
                }
                return super.resolveSpecifiedDataSource(dataSource);
            }
        };
        DataSource read1 = mock(DataSource.class);
        failing.addReadDataSource("read1", read1, 1);

        assertThatThrownBy(() -> failing.addReadDataSource("read3", rejected, 1))
                .isInstanceOf(IllegalStateException.class)
                .hasMessage("cannot resolve")
                .satisfies(e -> assertThat(e.getSuppressed())
                        .singleElement()
                        .satisfies(suppressed -> assertThat(suppressed).hasMessage("removeWeight failed")));

        verify(balancer).setWeight("read3", 1);
        verify(balancer).removeWeight("read3");
        assertThat(failing.getReadDataSources()).isEqualTo(Map.of("read1", read1));
        assertThat(failing.getReadDataSourceKeys()).containsExactly("read1");
        assertThat(failing.getResolvedDataSources())
                .isEqualTo(Map.of(RoutingContext.WRITE, writeDataSource, "read1", read1));
    }

    @Test
    @DisplayName("addReadDataSource keeps the first exception and finishes the rollback when undoing the registration fails too")
    void addReadDataSourceFinishesRollbackWhenRollbackFails() {
        DataSource rejected = mock(DataSource.class);
        LoadBalancer balancer = mock(LoadBalancer.class);
        // refreshRouting() calls super.afterPropertiesSet() directly, so an override of afterPropertiesSet() is
        // never reached; resolveSpecifiedDataSource() is the hook that the refresh calls on this object.
        DataSourceRouter failing = new DataSourceRouter(writeDataSource, balancer) {
            private boolean publishFailed;

            @Override
            protected DataSource resolveSpecifiedDataSource(Object dataSource) {
                if (dataSource == rejected) {
                    publishFailed = true;
                    throw new IllegalStateException("publish failed");
                }
                if (publishFailed) {
                    // The rollback's own refresh of the routing targets fails as well
                    publishFailed = false;
                    throw new IllegalStateException("rollback failed");
                }
                return super.resolveSpecifiedDataSource(dataSource);
            }
        };
        failing.addReadDataSource("read1", mock(DataSource.class), 1);

        assertThatThrownBy(() -> failing.addReadDataSource("read3", rejected, 1))
                .isInstanceOf(IllegalStateException.class)
                .hasMessage("publish failed")
                .satisfies(e -> assertThat(e.getSuppressed())
                        .singleElement()
                        .satisfies(suppressed -> assertThat(suppressed).hasMessage("rollback failed")));

        verify(balancer).removeWeight("read3");
        assertThat(failing.getReadDataSources()).doesNotContainKey("read3");
        assertThat(failing.getReadDataSourceKeys()).doesNotContain("read3");
        assertThat(failing.getResolvedDataSources()).doesNotContainKey("read3");
    }

    @Test
    @DisplayName("addReadDataSource throws the original exception without suppressing it in itself when a rollback step throws the same object")
    void addReadDataSourceDoesNotSuppressExceptionInItself() {
        DataSource rejected = mock(DataSource.class);
        LoadBalancer balancer = mock(LoadBalancer.class);
        IllegalStateException failure = new IllegalStateException("publish failed");
        DataSourceRouter failing = new DataSourceRouter(writeDataSource, balancer) {
            private boolean publishFailed;

            @Override
            protected DataSource resolveSpecifiedDataSource(Object dataSource) {
                if (dataSource == rejected) {
                    publishFailed = true;
                    throw failure;
                }
                if (publishFailed) {
                    // The rollback's refresh fails with the very same exception object
                    publishFailed = false;
                    throw failure;
                }
                return super.resolveSpecifiedDataSource(dataSource);
            }
        };
        failing.addReadDataSource("read1", mock(DataSource.class), 1);

        assertThatThrownBy(() -> failing.addReadDataSource("read3", rejected, 1))
                .isSameAs(failure)
                .satisfies(e -> assertThat(e.getSuppressed()).isEmpty());

        verify(balancer).removeWeight("read3");
        assertThat(failing.getReadDataSources()).doesNotContainKey("read3");
        assertThat(failing.getReadDataSourceKeys()).doesNotContain("read3");
    }

    @Test
    @DisplayName("setReadDataSources applies the entries it validated even if the caller's map changes afterwards")
    void setReadDataSourcesAppliesTheValidatedEntries() {
        DataSource read3 = mock(DataSource.class);
        DataSource read4 = mock(DataSource.class);
        Map<String, DataSource> firstCall = new LinkedHashMap<>();
        firstCall.put("read3", read3);
        firstCall.put("read4", read4);
        Map<String, DataSource> laterCalls = new LinkedHashMap<>(firstCall);
        laterCalls.put("read5", null);

        router.setReadDataSources(new ChangingMap(firstCall, laterCalls));

        assertThat(router.getReadDataSources()).isEqualTo(firstCall);
        assertThat(router.getReadDataSourceKeys()).containsExactly("read3", "read4");
        assertThat(router.getResolvedDataSources())
                .isEqualTo(Map.of(RoutingContext.WRITE, writeDataSource, "read3", read3, "read4", read4));
    }

    @Test
    @DisplayName("removeReadDataSource closes an AutoCloseable replica once even when removeWeight throws")
    void removeReadDataSourceClosesAutoCloseableOnceWhenRemoveWeightThrows() throws Exception {
        LoadBalancer balancer = mock(LoadBalancer.class);
        doThrow(new IllegalStateException("removeWeight failed")).when(balancer).removeWeight("read3");
        router.setLoadBalancer(balancer);
        DataSource replica = mock(DataSource.class, withSettings().extraInterfaces(AutoCloseable.class));
        assertThat(replica).isNotInstanceOf(Closeable.class);
        router.addReadDataSource("read3", replica, 1);

        assertThatThrownBy(() -> router.removeReadDataSource("read3"))
                .isInstanceOf(IllegalStateException.class)
                .hasMessage("removeWeight failed");

        verify((AutoCloseable) replica, times(1)).close();
        assertInitialReplicasUnchanged();
    }

    @Test
    @DisplayName("A failure to close a removed replica is logged with the key and the exception type only")
    void closeFailureIsLoggedWithKeyAndExceptionTypeOnly() throws Exception {
        DataSource replica = mock(DataSource.class, withSettings().extraInterfaces(Closeable.class));
        doThrow(new IOException("close failed for jdbc:h2:mem:" + MARKER)).when((Closeable) replica).close();
        router.addReadDataSource("replica-x", replica, 1);

        List<ILoggingEvent> events = captureRouterLog(() -> router.removeReadDataSource("replica-x"));

        verify((Closeable) replica, times(1)).close();
        assertThat(events)
                .filteredOn(event -> event.getLevel() == Level.WARN)
                .singleElement()
                .satisfies(event -> assertThat(event.getFormattedMessage())
                        .contains("[replica-x]")
                        .contains(IOException.class.getName()));
        assertThat(events).allSatisfy(event -> {
            assertThat(event.getFormattedMessage()).doesNotContain(MARKER);
            assertThat(event.getThrowableProxy()).isNull();
        });
    }

    @Test
    @DisplayName("A key of Unicode whitespace is rejected by addReadDataSource and setReadDataSources")
    void unicodeWhitespaceKeyIsRejected() {
        String emSpace = "\u2003";

        assertThatThrownBy(() -> router.addReadDataSource(emSpace, mock(DataSource.class), 1))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("Read DataSource key must not be blank: [" + emSpace + "]");
        assertThatThrownBy(() -> router.setReadDataSources(Map.of(emSpace, mock(DataSource.class))))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("Read DataSource key must not be blank: [" + emSpace + "]");

        assertInitialReplicasUnchanged();
    }

    @Test
    @DisplayName("Removing a read key does not close a DataSource that is also the write DataSource")
    void removeReadDataSourceDoesNotCloseWriteDataSource() throws Exception {
        DataSource shared = mock(DataSource.class, withSettings().extraInterfaces(AutoCloseable.class));
        DataSourceRouter sharing = new DataSourceRouter(shared, new RoundRobinLoadBalancer());
        sharing.addReadDataSource("r1", shared, 1);

        sharing.removeReadDataSource("r1");

        verify((AutoCloseable) shared, never()).close();
        assertThat(sharing.getReadDataSourceKeys()).isEmpty();
        assertThat(sharing.getResolvedDataSources().get(RoutingContext.WRITE)).isSameAs(shared);
    }

    @Test
    @DisplayName("Removing a read key does not close a DataSource that is the target of a proxied write DataSource")
    void removeReadDataSourceDoesNotCloseTargetOfProxiedWriteDataSource() throws Exception {
        DataSource shared = mock(DataSource.class, withSettings().extraInterfaces(AutoCloseable.class));
        ProxyFactory proxyFactory = new ProxyFactory();
        proxyFactory.setTarget(shared);
        proxyFactory.setInterfaces(DataSource.class);
        DataSource proxiedWrite = (DataSource) proxyFactory.getProxy();
        DataSourceRouter sharing = new DataSourceRouter(proxiedWrite, new RoundRobinLoadBalancer());
        sharing.addReadDataSource("r1", shared, 1);

        sharing.removeReadDataSource("r1");

        verify((AutoCloseable) shared, never()).close();
    }

    @Test
    @DisplayName("Removing a read key does not close a DataSource that is the target of a write DataSource behind two proxies")
    void removeReadDataSourceDoesNotCloseTargetOfNestedWriteProxies() throws Exception {
        DataSource shared = mock(DataSource.class, withSettings().extraInterfaces(AutoCloseable.class));
        DataSource outerProxy = proxyOf(new SingletonTargetSource(proxyOf(new SingletonTargetSource(shared))));
        DataSourceRouter sharing = new DataSourceRouter(outerProxy, new RoundRobinLoadBalancer());
        sharing.addReadDataSource("r1", shared, 1);

        sharing.removeReadDataSource("r1");

        verify((AutoCloseable) shared, never()).close();
    }

    @Test
    @DisplayName("The in-use check on remove returns every target it borrows from the write DataSource's TargetSource")
    void removeReadDataSourceReleasesBorrowedWriteTargets() throws Exception {
        CountingTargetSource targetSource = new CountingTargetSource(mock(DataSource.class));
        DataSourceRouter proxied = new DataSourceRouter(proxyOf(targetSource), new RoundRobinLoadBalancer());
        DataSource replica = mock(DataSource.class, withSettings().extraInterfaces(AutoCloseable.class));
        proxied.addReadDataSource("r1", replica, 1);

        proxied.removeReadDataSource("r1");

        verify((AutoCloseable) replica, times(1)).close();
        assertThat(targetSource.gets).isPositive();
        assertThat(targetSource.releases).isEqualTo(targetSource.gets);
    }

    @Test
    @DisplayName("A write proxy that cannot be resolved keeps the removed DataSource open and is logged with the exception type only")
    void removeReadDataSourceKeepsReplicaOpenWhenWriteProxyCannotBeResolved() throws Exception {
        TargetSource unresolvable = new CountingTargetSource(null) {
            @Override
            public Object getTarget() {
                throw new IllegalStateException("cannot resolve jdbc:h2:mem:" + MARKER);
            }
        };
        DataSourceRouter proxied = new DataSourceRouter(proxyOf(unresolvable), new RoundRobinLoadBalancer());
        DataSource replica = mock(DataSource.class, withSettings().extraInterfaces(AutoCloseable.class));
        proxied.addReadDataSource("r1", replica, 1);

        List<ILoggingEvent> events = captureRouterLog(() -> proxied.removeReadDataSource("r1"));

        verify((AutoCloseable) replica, never()).close();
        assertThat(events)
                .filteredOn(event -> event.getLevel() == Level.WARN)
                .singleElement()
                .satisfies(event -> assertThat(event.getFormattedMessage())
                        .contains("[r1]")
                        .contains(IllegalStateException.class.getName()));
        assertThat(events).allSatisfy(event -> {
            assertThat(event.getFormattedMessage()).doesNotContain(MARKER);
            assertThat(event.getThrowableProxy()).isNull();
        });
    }

    @Test
    @DisplayName("Releasing an outer write target that swaps the inner target does not hide that the removed DataSource is in use")
    void removeReadDataSourceChecksInnerLayersBeforeReleasingOuterTargets() throws Exception {
        DataSource shared = mock(DataSource.class, withSettings().extraInterfaces(AutoCloseable.class));
        HotSwappableTargetSource innerTargetSource = new HotSwappableTargetSource(shared);
        DataSource innerProxy = proxyOf(innerTargetSource);
        DataSource other = mock(DataSource.class);
        TargetSource outerTargetSource = new RecordingTargetSource("outer", innerProxy, new ArrayList<>(), null) {
            @Override
            public void releaseTarget(Object target) {
                // Returning the outer target changes what the inner proxy resolves to
                innerTargetSource.swap(other);
            }
        };
        DataSourceRouter sharing = new DataSourceRouter(proxyOf(outerTargetSource), new RoundRobinLoadBalancer());
        sharing.addReadDataSource("r1", shared, 1);

        sharing.removeReadDataSource("r1");

        verify((AutoCloseable) shared, never()).close();
    }

    @Test
    @DisplayName("The in-use check releases every borrowed write target after the walk, innermost first, when it finds a match")
    void removeReadDataSourceReleasesWriteTargetsInnermostFirstOnMatch() throws Exception {
        DataSource shared = mock(DataSource.class, withSettings().extraInterfaces(AutoCloseable.class));
        List<String> events = new ArrayList<>();
        DataSourceRouter proxied = new DataSourceRouter(threeRecordingLayersAround(shared, events, null),
                new RoundRobinLoadBalancer());
        proxied.addReadDataSource("r1", shared, 1);

        proxied.removeReadDataSource("r1");

        verify((AutoCloseable) shared, never()).close();
        assertThat(events).containsExactly(
                "get 1", "get 2", "get 3", "release 3", "release 2", "release 1");
    }

    @Test
    @DisplayName("The in-use check releases every borrowed write target after the walk, innermost first, when nothing matches")
    void removeReadDataSourceReleasesWriteTargetsInnermostFirstWithoutMatch() throws Exception {
        List<String> events = new ArrayList<>();
        DataSourceRouter proxied = new DataSourceRouter(threeRecordingLayersAround(mock(DataSource.class), events, null),
                new RoundRobinLoadBalancer());
        DataSource replica = mock(DataSource.class, withSettings().extraInterfaces(AutoCloseable.class));
        proxied.addReadDataSource("r1", replica, 1);

        proxied.removeReadDataSource("r1");

        verify((AutoCloseable) replica, times(1)).close();
        assertThat(events).containsExactly(
                "get 1", "get 2", "get 3", "release 3", "release 2", "release 1");
    }

    @Test
    @DisplayName("A failing release of one write target still releases the others and keeps the removed DataSource open")
    void removeReadDataSourceReleasesOtherWriteTargetsWhenOneReleaseFails() throws Exception {
        List<String> events = new ArrayList<>();
        DataSourceRouter proxied = new DataSourceRouter(
                threeRecordingLayersAround(mock(DataSource.class), events,
                        new UnsupportedOperationException("release failed for " + MARKER)),
                new RoundRobinLoadBalancer());
        DataSource replica = mock(DataSource.class, withSettings().extraInterfaces(AutoCloseable.class));
        proxied.addReadDataSource("r1", replica, 1);

        List<ILoggingEvent> logged = captureRouterLog(() -> proxied.removeReadDataSource("r1"));

        verify((AutoCloseable) replica, never()).close();
        assertThat(events).containsExactly(
                "get 1", "get 2", "get 3", "release 3", "release 2", "release 1");
        assertThat(logged)
                .filteredOn(event -> event.getLevel() == Level.WARN)
                .singleElement()
                .satisfies(event -> assertThat(event.getFormattedMessage())
                        .contains("[r1]")
                        .contains(UnsupportedOperationException.class.getName()));
        assertThat(logged).allSatisfy(event -> {
            assertThat(event.getFormattedMessage()).doesNotContain(MARKER);
            assertThat(event.getThrowableProxy()).isNull();
        });
    }

    @Test
    @DisplayName("An InterruptedException from releasing a write target restores the interrupt flag and keeps the DataSource open")
    void removeReadDataSourceRestoresInterruptWhenReleaseIsInterrupted() throws Exception {
        TargetSource interrupting = new RecordingTargetSource("1", mock(DataSource.class), new ArrayList<>(),
                new InterruptedException("release interrupted"));
        DataSourceRouter proxied = new DataSourceRouter(proxyOf(interrupting), new RoundRobinLoadBalancer());
        DataSource replica = mock(DataSource.class, withSettings().extraInterfaces(AutoCloseable.class));
        proxied.addReadDataSource("r1", replica, 1);

        try {
            proxied.removeReadDataSource("r1");

            assertThat(Thread.currentThread().isInterrupted()).isTrue();
            verify((AutoCloseable) replica, never()).close();
        } finally {
            Thread.interrupted();
        }
    }

    @Test
    @DisplayName("An InterruptedException suppressed by a failed write target lookup restores the interrupt flag")
    void removeReadDataSourceRestoresInterruptSuppressedByLookupFailure() throws Exception {
        TargetSource failingInner = new RecordingTargetSource("2", null, new ArrayList<>(), null) {
            @Override
            public Object getTarget() {
                throw new IllegalStateException("lookup failed");
            }
        };
        TargetSource interruptingOuter = new RecordingTargetSource("1", proxyOf(failingInner), new ArrayList<>(),
                new InterruptedException("release interrupted"));
        DataSourceRouter proxied = new DataSourceRouter(proxyOf(interruptingOuter), new RoundRobinLoadBalancer());
        DataSource replica = mock(DataSource.class, withSettings().extraInterfaces(AutoCloseable.class));
        proxied.addReadDataSource("r1", replica, 1);

        try {
            List<ILoggingEvent> logged = captureRouterLog(() -> proxied.removeReadDataSource("r1"));

            assertThat(Thread.currentThread().isInterrupted()).isTrue();
            verify((AutoCloseable) replica, never()).close();
            // The lookup failure is the exception that propagates; the release failure is suppressed by it
            assertThat(logged)
                    .filteredOn(event -> event.getLevel() == Level.WARN)
                    .singleElement()
                    .satisfies(event -> assertThat(event.getFormattedMessage())
                            .endsWith(": " + IllegalStateException.class.getName()));
        } finally {
            Thread.interrupted();
        }
    }

    @Test
    @DisplayName("An Error from releasing the inner write target still releases the outer target and propagates")
    void removeReadDataSourceReleasesOuterTargetWhenInnerReleaseThrowsError() throws Exception {
        List<String> events = new ArrayList<>();
        LinkageError releaseError = new LinkageError("inner release failed");
        DataSource inner = proxyOf(new RecordingTargetSource("2", mock(DataSource.class), events, releaseError));
        DataSourceRouter proxied = new DataSourceRouter(
                proxyOf(new RecordingTargetSource("1", inner, events, null)), new RoundRobinLoadBalancer());
        DataSource replica = mock(DataSource.class, withSettings().extraInterfaces(AutoCloseable.class));
        proxied.addReadDataSource("r1", replica, 1);

        assertThatThrownBy(() -> proxied.removeReadDataSource("r1")).isSameAs(releaseError);

        assertThat(events).containsExactly("get 1", "get 2", "release 2", "release 1");
        verify((AutoCloseable) replica, never()).close();
    }

    @Test
    @DisplayName("An Error from the walk propagates as the same instance even when a release also throws an Error")
    void removeReadDataSourcePropagatesWalkErrorOverReleaseError() throws Exception {
        List<String> events = new ArrayList<>();
        LinkageError walkError = new LinkageError("lookup failed");
        LinkageError releaseError = new LinkageError("release failed");
        DataSourceRouter proxied = new DataSourceRouter(outerAroundFailingInner(events, releaseError, walkError),
                new RoundRobinLoadBalancer());
        DataSource replica = mock(DataSource.class, withSettings().extraInterfaces(AutoCloseable.class));
        proxied.addReadDataSource("r1", replica, 1);

        assertThatThrownBy(() -> proxied.removeReadDataSource("r1"))
                .isSameAs(walkError)
                .satisfies(e -> assertThat(e.getSuppressed()).containsExactly(releaseError));

        // The inner layer was never borrowed; the outer one was offered back
        assertThat(events).containsExactly("get 1", "get 2", "release 1");
    }

    @Test
    @DisplayName("An InterruptedException from a release restores the interrupt flag when the walk exception cannot suppress it")
    void removeReadDataSourceRestoresInterruptWhenWalkExceptionDisablesSuppression() throws Exception {
        List<String> events = new ArrayList<>();
        DataSourceRouter proxied = new DataSourceRouter(
                outerAroundFailingInner(events, new InterruptedException("release interrupted"),
                        new UnsuppressibleException("lookup failed")),
                new RoundRobinLoadBalancer());
        DataSource replica = mock(DataSource.class, withSettings().extraInterfaces(AutoCloseable.class));
        proxied.addReadDataSource("r1", replica, 1);

        try {
            proxied.removeReadDataSource("r1");

            assertThat(Thread.currentThread().isInterrupted()).isTrue();
            verify((AutoCloseable) replica, never()).close();
            assertThat(events).containsExactly("get 1", "get 2", "release 1");
        } finally {
            Thread.interrupted();
        }
    }

    @Test
    @DisplayName("An InterruptedException from a release restores the interrupt flag when the walk throws an Error")
    void removeReadDataSourceRestoresInterruptWhenWalkThrowsError() throws Exception {
        List<String> events = new ArrayList<>();
        LinkageError walkError = new LinkageError("lookup failed");
        DataSourceRouter proxied = new DataSourceRouter(
                outerAroundFailingInner(events, new InterruptedException("release interrupted"), walkError),
                new RoundRobinLoadBalancer());
        DataSource replica = mock(DataSource.class, withSettings().extraInterfaces(AutoCloseable.class));
        proxied.addReadDataSource("r1", replica, 1);

        try {
            assertThatThrownBy(() -> proxied.removeReadDataSource("r1")).isSameAs(walkError);

            assertThat(Thread.currentThread().isInterrupted()).isTrue();
            assertThat(events).containsExactly("get 1", "get 2", "release 1");
        } finally {
            Thread.interrupted();
        }
    }

    @Test
    @DisplayName("An Error from a release propagates over an ordinary exception from the walk, which it suppresses")
    void removeReadDataSourcePropagatesReleaseErrorOverWalkException() throws Exception {
        List<String> events = new ArrayList<>();
        LinkageError releaseError = new LinkageError("release failed");
        IllegalStateException walkFailure = new IllegalStateException("lookup failed");
        DataSourceRouter proxied = new DataSourceRouter(outerAroundFailingInner(events, releaseError, walkFailure),
                new RoundRobinLoadBalancer());
        DataSource replica = mock(DataSource.class, withSettings().extraInterfaces(AutoCloseable.class));
        proxied.addReadDataSource("r1", replica, 1);

        assertThatThrownBy(() -> proxied.removeReadDataSource("r1"))
                .isSameAs(releaseError)
                .satisfies(e -> assertThat(e.getSuppressed()).contains(walkFailure));

        assertThat(events).containsExactly("get 1", "get 2", "release 1");
        verify((AutoCloseable) replica, never()).close();
    }

    @Test
    @DisplayName("An Error from a release propagates even when the walk exception has suppression disabled")
    void removeReadDataSourcePropagatesReleaseErrorOverUnsuppressibleWalkException() throws Exception {
        List<String> events = new ArrayList<>();
        LinkageError releaseError = new LinkageError("release failed");
        DataSourceRouter proxied = new DataSourceRouter(
                outerAroundFailingInner(events, releaseError, new UnsuppressibleException("lookup failed")),
                new RoundRobinLoadBalancer());
        DataSource replica = mock(DataSource.class, withSettings().extraInterfaces(AutoCloseable.class));
        proxied.addReadDataSource("r1", replica, 1);

        assertThatThrownBy(() -> proxied.removeReadDataSource("r1")).isSameAs(releaseError);

        assertThat(events).containsExactly("get 1", "get 2", "release 1");
    }

    @Test
    @DisplayName("An InterruptedException that a lookup failure suppresses restores the interrupt flag")
    void removeReadDataSourceRestoresInterruptSuppressedInsideLookupFailure() throws Exception {
        RuntimeException lookupFailure = new RuntimeException("lookup failed");
        lookupFailure.addSuppressed(new InterruptedException("lookup interrupted"));
        DataSourceRouter proxied = new DataSourceRouter(
                outerAroundFailingInner(new ArrayList<>(), null, lookupFailure), new RoundRobinLoadBalancer());
        DataSource replica = mock(DataSource.class, withSettings().extraInterfaces(AutoCloseable.class));
        proxied.addReadDataSource("r1", replica, 1);

        try {
            proxied.removeReadDataSource("r1");

            assertThat(Thread.currentThread().isInterrupted()).isTrue();
            verify((AutoCloseable) replica, never()).close();
        } finally {
            Thread.interrupted();
        }
    }

    @Test
    @DisplayName("An InterruptedException that causes a lookup failure restores the interrupt flag")
    void removeReadDataSourceRestoresInterruptCausingLookupFailure() throws Exception {
        RuntimeException lookupFailure = new RuntimeException("lookup failed",
                new InterruptedException("lookup interrupted"));
        DataSourceRouter proxied = new DataSourceRouter(
                outerAroundFailingInner(new ArrayList<>(), null, lookupFailure), new RoundRobinLoadBalancer());
        DataSource replica = mock(DataSource.class, withSettings().extraInterfaces(AutoCloseable.class));
        proxied.addReadDataSource("r1", replica, 1);

        try {
            proxied.removeReadDataSource("r1");

            assertThat(Thread.currentThread().isInterrupted()).isTrue();
            verify((AutoCloseable) replica, never()).close();
        } finally {
            Thread.interrupted();
        }
    }

    @Test
    @DisplayName("A cause and suppressed cycle without an InterruptedException ends and does not interrupt the thread")
    void removeReadDataSourceEndsOnCyclicFailureGraph() throws Exception {
        RuntimeException first = new RuntimeException("lookup failed");
        RuntimeException second = new RuntimeException("nested failure");
        first.initCause(second);
        second.addSuppressed(first);
        DataSourceRouter proxied = new DataSourceRouter(
                outerAroundFailingInner(new ArrayList<>(), null, first), new RoundRobinLoadBalancer());
        DataSource replica = mock(DataSource.class, withSettings().extraInterfaces(AutoCloseable.class));
        proxied.addReadDataSource("r1", replica, 1);

        try {
            // Runs in its own thread, so the interrupt flag is read there
            boolean interrupted = assertTimeoutPreemptively(Duration.ofSeconds(10), () -> {
                proxied.removeReadDataSource("r1");
                return Thread.currentThread().isInterrupted();
            });

            assertThat(interrupted).isFalse();
            verify((AutoCloseable) replica, never()).close();
        } finally {
            Thread.interrupted();
        }
    }

    @Test
    @DisplayName("A DataSource registered under two read keys is closed only when the last key is removed")
    void removeReadDataSourceClosesSharedReplicaWithItsLastKey() throws Exception {
        DataSource shared = mock(DataSource.class, withSettings().extraInterfaces(AutoCloseable.class));
        router.addReadDataSource("r1", shared, 1);
        router.addReadDataSource("r2", shared, 1);

        router.removeReadDataSource("r1");
        verify((AutoCloseable) shared, never()).close();

        router.removeReadDataSource("r2");
        verify((AutoCloseable) shared, times(1)).close();
        assertInitialReplicasUnchanged();
    }

    @Test
    @DisplayName("A key made only of whitespace, space or control characters is rejected, a key with a visible character is not")
    void keyOfOnlyInvisibleCharactersIsRejected() {
        for (String key : new String[] { "\u0000", "\u2003" }) {
            assertThatThrownBy(() -> router.addReadDataSource(key, mock(DataSource.class), 1))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessage("Read DataSource key must not be blank: [" + key + "]");
        }
        assertInitialReplicasUnchanged();

        DataSource visible = mock(DataSource.class);
        router.addReadDataSource("r\u0000", visible, 1);
        assertThat(router.getDataSource("r\u0000")).isSameAs(visible);
    }

    private static DataSource proxyOf(TargetSource targetSource) {
        ProxyFactory proxyFactory = new ProxyFactory();
        proxyFactory.setTargetSource(targetSource);
        proxyFactory.setInterfaces(DataSource.class);
        return (DataSource) proxyFactory.getProxy();
    }

    /**
     * Three nested proxies around {@code innermost}, each with a non-static {@link RecordingTargetSource} named
     * "1" (outermost) to "3" (innermost). Layer "2" fails on release with {@code middleReleaseFailure} if given.
     */
    private static DataSource threeRecordingLayersAround(DataSource innermost, List<String> events,
            Exception middleReleaseFailure) {
        DataSource layer3 = proxyOf(new RecordingTargetSource("3", innermost, events, null));
        DataSource layer2 = proxyOf(new RecordingTargetSource("2", layer3, events, middleReleaseFailure));
        return proxyOf(new RecordingTargetSource("1", layer2, events, null));
    }

    /** A non-static TargetSource that records each borrow and release and can fail on release. */
    private static class RecordingTargetSource implements TargetSource {

        private final String name;
        private final Object target;
        private final List<String> events;
        private final Throwable releaseFailure;

        RecordingTargetSource(String name, Object target, List<String> events, Throwable releaseFailure) {
            this.name = name;
            this.target = target;
            this.events = events;
            this.releaseFailure = releaseFailure;
        }

        @Override
        public Class<?> getTargetClass() {
            return DataSource.class;
        }

        @Override
        public boolean isStatic() {
            return false;
        }

        @Override
        public Object getTarget() throws Exception {
            events.add("get " + name);
            return target;
        }

        @Override
        public void releaseTarget(Object target) throws Exception {
            events.add("release " + name);
            if (releaseFailure instanceof Error error) {
                throw error;
            }
            if (releaseFailure instanceof Exception exception) {
                throw exception;
            }
        }
    }

    /** An exception that ignores {@link Throwable#addSuppressed}. */
    private static class UnsuppressibleException extends RuntimeException {

        UnsuppressibleException(String message) {
            super(message, null, false, true);
        }
    }

    /** Two nested write proxies: the outer layer "1" around the inner layer "2" whose getTarget() throws. */
    private static DataSource outerAroundFailingInner(List<String> events, Throwable outerReleaseFailure,
            RuntimeException innerLookupFailure) {
        TargetSource inner = new RecordingTargetSource("2", null, events, null) {
            @Override
            public Object getTarget() {
                events.add("get 2");
                throw innerLookupFailure;
            }
        };
        return proxyOf(new RecordingTargetSource("1", proxyOf(inner), events, outerReleaseFailure));
    }

    /** Like {@link #outerAroundFailingInner} with an Error from the inner getTarget(). */
    private static DataSource outerAroundFailingInner(List<String> events, Throwable outerReleaseFailure,
            Error innerLookupFailure) {
        TargetSource inner = new RecordingTargetSource("2", null, events, null) {
            @Override
            public Object getTarget() {
                events.add("get 2");
                throw innerLookupFailure;
            }
        };
        return proxyOf(new RecordingTargetSource("1", proxyOf(inner), events, outerReleaseFailure));
    }

    /** A non-static TargetSource that counts how often a target is borrowed and returned. */
    private static class CountingTargetSource implements TargetSource {

        private final DataSource target;
        int gets;
        int releases;

        CountingTargetSource(DataSource target) {
            this.target = target;
        }

        @Override
        public Class<?> getTargetClass() {
            return DataSource.class;
        }

        @Override
        public boolean isStatic() {
            return false;
        }

        @Override
        public Object getTarget() {
            gets++;
            return target;
        }

        @Override
        public void releaseTarget(Object target) {
            releases++;
        }
    }

    private static List<ILoggingEvent> captureRouterLog(Runnable action) {
        Logger logger = (Logger) LoggerFactory.getLogger(DataSourceRouter.class);
        Level previousLevel = logger.getLevel();
        ListAppender<ILoggingEvent> appender = new ListAppender<>();
        appender.start();
        logger.setLevel(Level.WARN);
        logger.addAppender(appender);
        try {
            action.run();
        } finally {
            logger.detachAppender(appender);
            logger.setLevel(previousLevel);
        }
        return appender.list;
    }

    /**
     * A map whose entries change after the first call to {@link #entrySet()}, like a map another thread
     * modifies while the router reads it.
     */
    private static final class ChangingMap extends AbstractMap<String, DataSource> {

        private final Map<String, DataSource> firstCall;
        private final Map<String, DataSource> laterCalls;
        private int entrySetCalls;

        ChangingMap(Map<String, DataSource> firstCall, Map<String, DataSource> laterCalls) {
            this.firstCall = firstCall;
            this.laterCalls = laterCalls;
        }

        @Override
        public Set<Entry<String, DataSource>> entrySet() {
            entrySetCalls++;
            return entrySetCalls == 1 ? firstCall.entrySet() : laterCalls.entrySet();
        }

        @Override
        public int size() {
            // Answered without entrySet(), so that only reading the entries counts as a call
            return firstCall.size();
        }
    }

    private DataSourceRouter weightedRouterWithS1AndS2() {
        DataSourceRouter weighted = new DataSourceRouter(writeDataSource,
                new WeightedRoundRobinLoadBalancer(Map.of("s1", 1, "s2", 2)));
        Map<String, DataSource> replicas = new LinkedHashMap<>();
        replicas.put("s1", mock(DataSource.class));
        replicas.put("s2", mock(DataSource.class));
        weighted.setReadDataSources(replicas);
        return weighted;
    }

    private static Map<Object, Integer> countReads(DataSourceRouter target, int reads) {
        Map<Object, Integer> counts = new HashMap<>();
        RoutingContext.set(RoutingContext.READ);
        try {
            for (int i = 0; i < reads; i++) {
                counts.merge(target.determineCurrentLookupKey(), 1, Integer::sum);
            }
        } finally {
            RoutingContext.clear();
        }
        return counts;
    }

    private void assertInitialReplicasUnchanged() {
        assertThat(router.getReadDataSources())
                .isEqualTo(Map.of("read1", readDataSource1, "read2", readDataSource2));
        assertThat(router.getReadDataSourceKeys()).containsExactlyInAnyOrder("read1", "read2");
        assertThat(router.getResolvedDataSources()).isEqualTo(Map.of(
                RoutingContext.WRITE, writeDataSource,
                "read1", readDataSource1,
                "read2", readDataSource2));
    }
}
