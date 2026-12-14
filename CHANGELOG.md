# Changelog

All notable changes to this project are documented in this file.

## [Unreleased]

> Releasing these changes requires publishing new versions of both `routemate-core` and `routemate-spring-boot-starter`. The starter now builds against the core module in this repository, and `1.0.0` / `1.0.1` on Maven Central do not contain these changes.

### Build

- The starter and the example application now build against the modules in this repository instead of the artifacts published to Maven Central, so a source change is exercised by the example and by the starter's own tests.
- `gradlew` is now executable.
- Added a GitHub Actions workflow that runs `./gradlew build` on pull requests and on pushes to `master`.
