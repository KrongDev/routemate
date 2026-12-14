package io.github.krongdev.routemate.core.routing;

import io.github.krongdev.routemate.core.balancer.RoundRobinLoadBalancer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import javax.sql.DataSource;
import java.util.HashMap;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;

class DataSourceRouterTest {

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
                    .hasMessageContaining(String.valueOf(key));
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
