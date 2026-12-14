package io.github.krongdev.routemate.core.health;

import io.github.krongdev.routemate.core.routing.DataSourceRouter;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import javax.sql.DataSource;
import java.sql.Connection;
import java.time.Duration;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThatCode;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.timeout;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class DataSourceHealthCheckerTest {

    private DataSourceRouter router;
    private DataSourceHealthChecker checker;

    @BeforeEach
    void setUp() throws Exception {
        // The first replica fails like a HikariCP pool without a JDBC URL.
        DataSource broken = mock(DataSource.class);
        when(broken.getConnection())
                .thenThrow(new IllegalArgumentException("jdbcUrl is required with driverClassName."));

        Connection connection = mock(Connection.class);
        when(connection.isValid(anyInt())).thenReturn(true);
        DataSource working = mock(DataSource.class);
        when(working.getConnection()).thenReturn(connection);

        router = mock(DataSourceRouter.class);
        when(router.getReadDataSources()).thenReturn(Map.of("broken", broken, "working", working));
        when(router.getReadDataSourceKeys()).thenReturn(List.of("broken", "working"));
    }

    @AfterEach
    void tearDown() {
        if (checker != null) {
            checker.shutdown();
        }
    }

    @Test
    @DisplayName("An unchecked exception from one replica marks it unhealthy and the next replica is still checked")
    void uncheckedExceptionMarksReplicaUnhealthyAndNextReplicaIsChecked() {
        checker = new DataSourceHealthChecker(router, Duration.ofSeconds(10), Duration.ofSeconds(1), null);

        assertThatCode(checker::checkHealth).doesNotThrowAnyException();

        verify(router).markUnhealthy("broken");
        verify(router).markHealthy("working");
        verify(router, never()).markHealthy("broken");
        verify(router, never()).markUnhealthy("working");
    }

    @Test
    @DisplayName("The scheduled health check keeps running after a replica throws an unchecked exception")
    void scheduledCheckKeepsRunningAfterUncheckedException() {
        checker = new DataSourceHealthChecker(router, Duration.ofMillis(20), Duration.ofSeconds(1), null);

        checker.start();

        verify(router, timeout(5_000).atLeast(3)).markUnhealthy("broken");
        verify(router, timeout(5_000).atLeast(3)).markHealthy("working");
    }
}
