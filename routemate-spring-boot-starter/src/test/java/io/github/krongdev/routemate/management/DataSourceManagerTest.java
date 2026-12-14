package io.github.krongdev.routemate.management;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import io.github.krongdev.routemate.autoconfigure.DataSourceConfigurationProperties.PoolProperties;
import io.github.krongdev.routemate.core.balancer.RoundRobinLoadBalancer;
import io.github.krongdev.routemate.core.routing.DataSourceRouter;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import javax.sql.DataSource;
import java.io.Closeable;
import java.sql.SQLException;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.withSettings;

class DataSourceManagerTest {

    private static final String MARKER = "routemate-marker";

    private final Logger managerLogger = (Logger) LoggerFactory.getLogger(DataSourceManager.class);
    private final ListAppender<ILoggingEvent> appender = new ListAppender<>();
    private Level previousLevel;

    private final Logger routerLogger = (Logger) LoggerFactory.getLogger(DataSourceRouter.class);
    private final ListAppender<ILoggingEvent> routerAppender = new ListAppender<>();
    private Level previousRouterLevel;

    private DataSourceRouter router;
    private DataSourceManager manager;

    @BeforeEach
    void setUp() {
        previousLevel = managerLogger.getLevel();
        managerLogger.setLevel(Level.DEBUG);
        appender.start();
        managerLogger.addAppender(appender);

        previousRouterLevel = routerLogger.getLevel();
        routerLogger.setLevel(Level.DEBUG);
        routerAppender.start();
        routerLogger.addAppender(routerAppender);

        router = new DataSourceRouter(
                new DriverManagerDataSource("jdbc:h2:mem:routemate-manager-write"), new RoundRobinLoadBalancer());

        PoolProperties pool = new PoolProperties();
        pool.setConnectionTimeout(250);
        pool.setMaximumPoolSize(1);
        pool.setMinimumIdle(1);
        manager = new DataSourceManager(router, pool);
    }

    @AfterEach
    void tearDown() {
        managerLogger.detachAppender(appender);
        managerLogger.setLevel(previousLevel);
        routerLogger.detachAppender(routerAppender);
        routerLogger.setLevel(previousRouterLevel);
    }

    @Test
    @DisplayName("Adding a reachable replica does not log its JDBC URL")
    void addingReachableReplicaDoesNotLogUrl() {
        manager.addReadDataSource("ok", "jdbc:h2:mem:" + MARKER + "-ok", "sa", "", 1);

        assertThat(router.getReadDataSourceKeys()).containsExactly("ok");
        assertThat(appender.list).isNotEmpty();
        assertNoEventCarriesMarkerOrThrowable();

        manager.removeReadDataSource("ok");
    }

    @Test
    @DisplayName("Failing to connect logs one error without the JDBC URL or the driver message")
    void failingReplicaLogsOneErrorWithoutUrlOrDriverMessage() {
        // H2 refuses to create a missing in-memory database with IFEXISTS=TRUE and names it in the SQLException
        String url = "jdbc:h2:mem:" + MARKER + "-fail;IFEXISTS=TRUE";

        assertThatThrownBy(() -> manager.addReadDataSource("fail", url, "sa", "", 1))
                .isInstanceOf(RuntimeException.class)
                .hasMessage("Failed to connect to new DataSource")
                .cause()
                .isInstanceOf(SQLException.class)
                .hasMessageContaining(MARKER);

        assertThat(router.getReadDataSourceKeys()).isEmpty();
        assertThat(appender.list).filteredOn(event -> event.getLevel() == Level.ERROR).hasSize(1);
        assertNoEventCarriesMarkerOrThrowable();
    }

    @Test
    @DisplayName("Failing to close a removed replica logs its key and the exception type only")
    void closeFailureLogsKeyAndExceptionTypeOnly() throws Exception {
        // AutoCloseable but not Closeable: the router closes every AutoCloseable replica it removes
        DataSource replica = mock(DataSource.class, withSettings().extraInterfaces(AutoCloseable.class));
        assertThat(replica).isNotInstanceOf(Closeable.class);
        doThrow(new SQLException("close failed for " + MARKER)).when((AutoCloseable) replica).close();
        router.addReadDataSource("replica-x", replica, 1);

        manager.removeReadDataSource("replica-x");

        verify((AutoCloseable) replica, times(1)).close();
        assertThat(router.getReadDataSourceKeys()).isEmpty();
        assertThat(routerAppender.list)
                .filteredOn(event -> event.getLevel() == Level.WARN
                        && event.getFormattedMessage().startsWith("Error closing DataSource"))
                .singleElement()
                .satisfies(event -> assertThat(event.getFormattedMessage())
                        .contains("[replica-x]")
                        .contains(SQLException.class.getName()));
        assertNoEventCarriesMarkerOrThrowable();
    }

    @Test
    @DisplayName("A key of Unicode whitespace is rejected before a pool is opened")
    void unicodeWhitespaceKeyIsRejectedBeforeOpeningPool() {
        String emSpace = "\u2003";

        assertThatThrownBy(() -> manager.addReadDataSource(emSpace, "jdbc:h2:mem:" + MARKER + "-blank", "sa", "", 1))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("key must not be empty");
        assertThatThrownBy(() -> manager.removeReadDataSource(emSpace))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("key must not be empty");

        assertThat(router.getReadDataSourceKeys()).isEmpty();
        assertThat(appender.list).isEmpty();
    }

    @Test
    @DisplayName("A key made only of whitespace, space or control characters is rejected, a key with a visible character is not")
    void keyOfOnlyInvisibleCharactersIsRejected() {
        for (String key : new String[] { "\u0000", "\u2003" }) {
            assertThatThrownBy(() -> manager.addReadDataSource(key, "jdbc:h2:mem:routemate-invisible-key", "sa", "", 1))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessage("key must not be empty");
        }
        assertThat(router.getReadDataSourceKeys()).isEmpty();

        manager.addReadDataSource("r\u0000", "jdbc:h2:mem:routemate-visible-key", "sa", "", 1);
        assertThat(router.getReadDataSourceKeys()).containsExactly("r\u0000");

        // Close the pool that the add opened
        manager.removeReadDataSource("r\u0000");
    }

    private void assertNoEventCarriesMarkerOrThrowable() {
        assertThat(appender.list).allSatisfy(event -> {
            assertThat(event.getFormattedMessage()).doesNotContain(MARKER);
            assertThat(event.getThrowableProxy()).isNull();
        });
        assertThat(routerAppender.list).allSatisfy(event -> {
            assertThat(event.getFormattedMessage()).doesNotContain(MARKER);
            assertThat(event.getThrowableProxy()).isNull();
        });
    }
}
