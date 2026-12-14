package io.github.krongdev.routemate.core.health;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import io.github.krongdev.routemate.core.routing.DataSourceRouter;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.SQLException;
import java.time.Duration;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.timeout;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class DataSourceHealthCheckerTest {

    private static final String MARKER = "routemate-marker";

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

    @Test
    @DisplayName("A RuntimeException from a replica is logged with the key and the exception type, not its message")
    void runtimeExceptionIsLoggedWithoutItsMessage() throws Exception {
        // HikariCP's DriverDataSource puts the JDBC URL into the message of a RuntimeException like this one
        RuntimeException failure = new RuntimeException(
                "Driver org.h2.Driver claims to not accept jdbcUrl, jdbc:h2:mem:" + MARKER);

        List<ILoggingEvent> events = checkOnceAndCaptureLog(failure);

        assertThat(events)
                .filteredOn(event -> event.getLevel() == Level.WARN)
                .singleElement()
                .satisfies(event -> assertThat(event.getFormattedMessage())
                        .contains("[replica-x]")
                        .contains(RuntimeException.class.getName()));
        assertNoEventCarriesMarkerOrThrowable(events);
        verify(router).markUnhealthy("replica-x");
    }

    @Test
    @DisplayName("A SQLException from a replica is logged with the key, the exception type and the SQLState, not its message")
    void sqlExceptionIsLoggedWithSqlStateButWithoutItsMessage() throws Exception {
        SQLException failure = new SQLException("Access denied for user '" + MARKER + "'@'db.example.com'", "28000");

        List<ILoggingEvent> events = checkOnceAndCaptureLog(failure);

        assertThat(events)
                .filteredOn(event -> event.getLevel() == Level.WARN)
                .singleElement()
                .satisfies(event -> assertThat(event.getFormattedMessage())
                        .contains("[replica-x]")
                        .contains(SQLException.class.getName())
                        .contains("28000"));
        assertNoEventCarriesMarkerOrThrowable(events);
        verify(router).markUnhealthy("replica-x");
    }

    @Test
    @DisplayName("A SQLState in the standard five-character form is logged")
    void standardSqlStateIsLogged() throws Exception {
        List<ILoggingEvent> events = checkOnceAndCaptureLog(new SQLException("connection refused", "08001"));

        assertThat(events)
                .filteredOn(event -> event.getLevel() == Level.WARN)
                .singleElement()
                .satisfies(event -> assertThat(event.getFormattedMessage())
                        .isEqualTo("Health check failed for [replica-x]: java.sql.SQLException, SQLState [08001]"));
    }

    @Test
    @DisplayName("A SQLState that is not in the standard five-character form is left out of the log")
    void nonStandardSqlStateIsNotLogged() throws Exception {
        // SQLException does not check the format, so a driver can put any text into the SQLState
        List<ILoggingEvent> events = checkOnceAndCaptureLog(
                new SQLException("connection refused", MARKER + "-sqlstate-xyz"));

        assertThat(events)
                .filteredOn(event -> event.getLevel() == Level.WARN)
                .singleElement()
                .satisfies(event -> assertThat(event.getFormattedMessage())
                        .isEqualTo("Health check failed for [replica-x]: java.sql.SQLException"));
        assertNoEventCarriesMarkerOrThrowable(events);
    }

    private List<ILoggingEvent> checkOnceAndCaptureLog(Exception failure) throws Exception {
        DataSource failing = mock(DataSource.class);
        when(failing.getConnection()).thenThrow(failure);
        router = mock(DataSourceRouter.class);
        when(router.getReadDataSources()).thenReturn(Map.of("replica-x", failing));
        when(router.getReadDataSourceKeys()).thenReturn(List.of("replica-x"));
        checker = new DataSourceHealthChecker(router, Duration.ofSeconds(10), Duration.ofSeconds(1), null);

        Logger logger = (Logger) LoggerFactory.getLogger(DataSourceHealthChecker.class);
        Level previousLevel = logger.getLevel();
        ListAppender<ILoggingEvent> appender = new ListAppender<>();
        appender.start();
        logger.setLevel(Level.WARN);
        logger.addAppender(appender);
        try {
            checker.checkHealth();
        } finally {
            logger.detachAppender(appender);
            logger.setLevel(previousLevel);
        }
        return appender.list;
    }

    private static void assertNoEventCarriesMarkerOrThrowable(List<ILoggingEvent> events) {
        assertThat(events).allSatisfy(event -> {
            assertThat(event.getFormattedMessage()).doesNotContain(MARKER);
            assertThat(event.getThrowableProxy()).isNull();
        });
    }
}
