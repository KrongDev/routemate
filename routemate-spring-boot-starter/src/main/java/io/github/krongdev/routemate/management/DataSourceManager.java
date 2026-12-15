package io.github.krongdev.routemate.management;

import com.zaxxer.hikari.HikariDataSource;
import io.github.krongdev.routemate.autoconfigure.DataSourceConfigurationProperties.PoolProperties;
import io.github.krongdev.routemate.core.routing.DataSourceRouter;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.SQLException;

/**
 * Service to manage dynamic DataSource operations.
 * Handles creation, validation, and safe removal of DataSources.
 * <p>
 * Management APIs never affect the write data source.
 */
public class DataSourceManager {

    private static final Logger log = LoggerFactory.getLogger(DataSourceManager.class);

    private final DataSourceRouter router;
    private final PoolProperties poolTemplate;

    public DataSourceManager(DataSourceRouter router, PoolProperties poolTemplate) {
        this.router = router;
        this.poolTemplate = poolTemplate != null ? poolTemplate : new PoolProperties();
    }

    public void addReadDataSource(String key, String url, String username, String password, int weight) {
        if (isBlankKey(key))
            throw new IllegalArgumentException("key must not be empty");
        if (url == null || url.trim().isEmpty())
            throw new IllegalArgumentException("url must not be empty");

        // Prevent overwriting existing datasource (potential leak)
        if (router.getDataSource(key) != null) {
            throw new IllegalStateException("DataSource key already exists: " + key);
        }

        log.info("Request to add DataSource key=[{}]", key);
        log.warn("Adding new Read DataSource: key=[{}]", key);

        HikariDataSource ds = new HikariDataSource();
        ds.setJdbcUrl(url);
        ds.setUsername(username);
        ds.setPassword(password);

        // Apply template settings
        ds.setMaximumPoolSize(poolTemplate.getMaximumPoolSize());
        ds.setMinimumIdle(poolTemplate.getMinimumIdle());
        ds.setConnectionTimeout(poolTemplate.getConnectionTimeout());
        ds.setIdleTimeout(poolTemplate.getIdleTimeout());
        ds.setMaxLifetime(poolTemplate.getMaxLifetime());

        // Essential validation before adding to rotation
        try (Connection conn = ds.getConnection()) {
            log.info("DataSource [{}] connection test successful.", key);
        } catch (SQLException e) {
            // The JDBC URL and the driver message can carry credentials; the caller gets them through the cause
            log.error("Failed to validate new DataSource key={}", key);
            ds.close();
            throw new RuntimeException("Failed to connect to new DataSource", e);
        }

        try {
            router.addReadDataSource(key, ds, weight);
        } catch (Exception e) {
            log.error("Failed to register DataSource with Router key={}", key);
            ds.close(); // Safety close
            throw e;
        }
    }

    public void removeReadDataSource(String key) {
        if (isBlankKey(key))
            throw new IllegalArgumentException("key must not be empty");

        log.warn("Removing Read DataSource: key=[{}]", key);

        DataSource ds = router.getDataSource(key);
        if (ds == null) {
            log.warn("DataSource key=[{}] not found, nothing to remove.", key);
            return;
        }

        // Check if trying to remove WRITE (obsolete check if only readDataSources
        // managed, but safe)
        if ("WRITE".equals(key)) {
            throw new IllegalArgumentException("Cannot remove WRITE DataSource");
        }

        // The router closes the removed DataSource
        router.removeReadDataSource(key);
    }

    /** A key is blank when it is null or every code point is whitespace, a space character or a control character. */
    private static boolean isBlankKey(String key) {
        return key == null || key.codePoints().allMatch(codePoint -> Character.isWhitespace(codePoint)
                || Character.isSpaceChar(codePoint)
                || Character.isISOControl(codePoint));
    }
}
