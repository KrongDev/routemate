# Changelog

All notable changes to this project are documented in this file.

## [Unreleased]

> Releasing these changes requires publishing new versions of both `routemate-core` and `routemate-spring-boot-starter`. The starter now builds against the core module in this repository, and `1.0.0` / `1.0.1` on Maven Central do not contain these changes.

### Changed

- `DataSourceRouter` rejects a read replica named `WRITE`, a blank name, a `null` DataSource, and a name that is already registered. `WRITE` is the key of the write DataSource, and a replica with that name used to replace it silently.
- `LoadBalancer` has two new default methods, `setWeight(String, int)` and `removeWeight(String)`. `DataSourceRouter` calls them when a replica is added or removed at runtime. `updateWeights(Map)` keeps replacing the whole configuration. A custom `LoadBalancer` keeps receiving `updateWeights(Map.of(key, weight))` on add unless it overrides `setWeight`.

### Fixed

- Adding a read replica at runtime no longer discards the weights of the existing replicas. Before, every read went to the newly added replica under the weighted round-robin strategy.
- Weighted round-robin now distributes reads by the weights of the healthy replicas only. Before, when a replica was unhealthy its share went to the next replica in the list instead of being split by weight.
- A health check that throws an unchecked exception for one replica no longer stops health checking for every replica. The replica is marked unhealthy and the next check runs as scheduled.
- A removed replica is taken out of routing before its pool is closed.

### Build

- The starter and the example application now build against the modules in this repository instead of the artifacts published to Maven Central, so a source change is exercised by the example and by the starter's own tests.
- `gradlew` is now executable.
- Added a GitHub Actions workflow that runs `./gradlew build` on pull requests and on pushes to `master`.
