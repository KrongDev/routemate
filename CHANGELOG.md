# Changelog

All notable changes to this project are documented in this file.

## [Unreleased]

> Releasing these changes requires publishing new versions of both `routemate-core` and `routemate-spring-boot-starter`. The starter now builds against the core module in this repository, and `1.0.0` / `1.0.1` on Maven Central do not contain these changes.

### Security

- The HTTP management endpoints (`POST /routemate/api/datasources`, `DELETE /routemate/api/datasources/{key}`) are no longer registered by default. They are unauthenticated and make the server connect to a JDBC URL taken from the request. Set `routemate.management.http.enabled=true` to register them in a servlet (Spring MVC) web application (reactive WebFlux applications no longer get them), restrict them to administrators with your application's security configuration, and restrict which hosts the server may connect to. **This changes the default behaviour of 1.0.1.** The condition also applies when the application's component scan covers the `io.github.krongdev.routemate.management` package.
- `DataSourceManager` no longer writes JDBC URLs or driver error messages in its own log messages, since both can carry credentials. The failure cause is still available on the exception it throws.
- A failed health check logs the replica key, the exception type and, for a `SQLException`, its SQLState if it has the standard five-character form, instead of the driver's error message. HikariCP and JDBC drivers can put the JDBC URL, the host or the user name into that message, and the check runs every 5 seconds by default.
- A failed request to the HTTP management endpoints gets a fixed plain-text response and the controller logs only the exception type: 400 for an `IllegalArgumentException` (for example a blank key or the key `WRITE`) and for a request body that cannot be read, 409 for an `IllegalStateException` (a key that is already registered), and 500 for any other `RuntimeException`. For a body that cannot be read, Spring's default handling used to log the parse error, which can quote the request body, including the password. Before, the exception reached the servlet container, which logs it with its causes, and a driver message in a cause can carry the JDBC URL or the user name. `DataSourceManager` still throws the original exception and cause to programmatic callers.

### Changed

- `DataSourceRouter` rejects a read replica named `WRITE`, a blank name (one made only of whitespace, space or control characters), a `null` DataSource, and a name that is already registered. `WRITE` is the key of the write DataSource, and a replica with that name used to replace it silently.
- `LoadBalancer` has two new default methods, `setWeight(String, int)` and `removeWeight(String)`. `DataSourceRouter` calls them when a replica is added or removed at runtime. `updateWeights(Map)` keeps replacing the whole configuration. A custom `LoadBalancer` keeps receiving `updateWeights(Map.of(key, weight))` on add unless it overrides `setWeight`.
- An unknown `routemate.routing.load-balance-strategy` now fails startup instead of silently falling back to round-robin. Supported values: `round-robin`, `random`, `weighted-round-robin`.
- A read replica configured without `url` now fails startup with a message naming the replica, instead of failing on its first connection.
- `WeightedRoundRobinLoadBalancer` gives a healthy replica without a configured weight the weight 1. Before, such a replica received no reads while any replica with a configured weight was healthy: with the weights `A=2` and the healthy replicas `A` and `D`, every read went to `A`; now `D` receives a third of them. The starter sets a weight for every replica, so applications that configure replicas through the starter are not affected. If you call `updateWeights(Map)` with only some of the replicas, pass a weight for every replica, so that no replica's share depends on the default weight.

### Fixed

- Adding a read replica at runtime no longer discards the weights of the existing replicas. Before, every read went to the newly added replica under the weighted round-robin strategy.
- Weighted round-robin now distributes reads by the weights of the healthy replicas only. Before, when a replica was unhealthy its share went to the next replica in the list instead of being split by weight.
- A health check that throws a `RuntimeException` for one replica no longer stops health checking for every replica. The replica is marked unhealthy and the next check runs as scheduled.
- A removed replica is taken out of routing before its pool is closed.
- `DataSourceRouter` closes a removed replica exactly once, also when a custom `LoadBalancer.removeWeight` throws, and `DataSourceManager` no longer closes it a second time. Before, a replica that is `AutoCloseable` but not `Closeable` stayed open when `removeWeight` threw. A failure to close is logged with the replica key and the exception type only.
- Removing a read key no longer closes a DataSource that is still in use. The router closes a removed DataSource only when it is neither the write DataSource, directly or as the target of the write DataSource's proxies (nested proxies included), nor registered under another read key. If the router cannot resolve a proxied write DataSource, it leaves the removed DataSource open and logs the exception type only.
- A replica added at runtime is registered for routing only after its weight is set, so no read reaches it before its weight applies and a rejected weight publishes nothing. An unhealthy mark left for the same key by an earlier registration no longer excludes the re-added replica.
- A read replica configured without `driver-class-name` no longer fails startup with a `NullPointerException`; the driver is resolved from the JDBC URL.
- `DELETE /routemate/api/datasources/{key}` now resolves its path variable. It failed before because the starter is not compiled with `-parameters`.
- The auto-configured `DataSourceManagementController` backs off when the application's component scan already registered one. With a fully-qualified bean name generator (`FullyQualifiedAnnotationBeanNameGenerator`), both were registered under different names and startup failed with `Ambiguous mapping`.

### Build

- The starter and the example application now build against the modules in this repository instead of the artifacts published to Maven Central, so a source change is exercised by the example and by the starter's own tests.
- `gradlew` is now executable.
- Added a GitHub Actions workflow that runs `./gradlew build` on pull requests and on pushes to `master`.
