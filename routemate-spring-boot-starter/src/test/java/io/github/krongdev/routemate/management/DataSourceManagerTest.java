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

import java.sql.SQLException;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class DataSourceManagerTest {

    private static final String MARKER = "routemate-marker";

    private final Logger managerLogger = (Logger) LoggerFactory.getLogger(DataSourceManager.class);
    private final ListAppender<ILoggingEvent> appender = new ListAppender<>();
    private Level previousLevel;

    private DataSourceRouter router;
    private DataSourceManager manager;

    @BeforeEach
    void setUp() {
        previousLevel = managerLogger.getLevel();
        managerLogger.setLevel(Level.DEBUG);
        appender.start();
        managerLogger.addAppender(appender);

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

    private void assertNoEventCarriesMarkerOrThrowable() {
        assertThat(appender.list).allSatisfy(event -> {
            assertThat(event.getFormattedMessage()).doesNotContain(MARKER);
            assertThat(event.getThrowableProxy()).isNull();
        });
    }
}
