# Routemate

## Why Routemate?

Most Spring Boot applications don't need full-blown sharding frameworks.
They just need a **safe, predictable way to separate reads and writes**.

**Routemate** is a lightweight database routing library designed for this exact need.
It focuses on the 80% most common read/write separation use cases, without introducing
new infrastructure, SQL rewriting, or operational complexity.

If you've ever thought:

* "ShardingSphere is too heavy for this"
* "I just want read replicas, not a distributed database"
* "I want something that behaves like Spring, not replaces it"

Then Routemate is for you.

## Features

### Core Routing

* **Zero-Code Read/Write Splitting**
* **Multi-Read Replica Support**

### Load Balancing

* Round-Robin (Default)
* Random
* Weighted Round-Robin

### Reliability

* Background Health Checks
* Automatic Master Fallback

### Operational Flexibility

* Programmatic DataSource Management
* Per-DataSource HikariCP Tuning

> With Routemate, you don't change your code.
> You just annotate your transactions correctly.

## Quick Start

### Prerequisites

* Java 17+
* Spring Boot 3.x
* Docker & Docker Compose (for running the examples)

### Installation

Add the dependency to your `build.gradle` (assuming published or local project):

```groovy
dependencies {
    implementation 'io.github.krongdev:routemate-spring-boot-starter:1.0.1'
}
```

> **Version note:** The configuration validation and the disabled-by-default HTTP endpoints described in this README
> apply to the release after 1.0.1. In 1.0.1, the HTTP management endpoints are registered by default in web
> applications, and `routemate.management.enabled: false` removes them together with the `DataSourceManager` bean.
> In 1.0.1 that setting does not help if your application's component scan covers the
> `io.github.krongdev.routemate.management` package: the scan registers the controller anyway, so the application
> either fails to start because no `DataSourceManager` bean exists, or keeps the endpoints if it defines its own
> `DataSourceManager` bean.

### Configuration

Configure your data sources in `application.yml`:

```yaml
spring:
  datasource:
    # Master DataSource (Standard Spring Boot config)
    url: jdbc:mysql://localhost:3306/mydb
    username: user
    password: password
    driver-class-name: com.mysql.cj.jdbc.Driver

routemate:
  enabled: true
  
  # Configure Read Replicas
  reads:
    slave-1:
      url: jdbc:mysql://localhost:3307/mydb
      username: read_user1
      password: read_password1
      driver-class-name: com.mysql.cj.jdbc.Driver
      weight: 1
    slave-2:
      url: jdbc:mysql://localhost:3308/mydb
      username: read_user2
      password: read_password2
      driver-class-name: com.mysql.cj.jdbc.Driver
      weight: 2
      
  # Routing Strategy
  routing:
    load-balance-strategy: weighted-round-robin
```

* Every read replica needs a `url`; startup fails with a message naming the replica when it is missing.
  `driver-class-name` is optional: when it is omitted, the driver is resolved from the JDBC URL.
* `WRITE` is reserved for the write DataSource. Startup fails if a bound read replica name is exactly `WRITE`.
* `routing.load-balance-strategy` accepts `round-robin` (default), `random` and `weighted-round-robin`, ignoring case.
  Startup fails on any other value.

### Options (Per-Replica Connection Pool Tuning)

Routemate allows fine-grained HikariCP configuration **per read replica**.
This is useful when replicas have different performance characteristics or connection limits.

```yaml
routemate:
  reads:
    slave-1:
      # -- datasource connection pool (HikariCP) --
      pool:
        maximum-pool-size: 10
        minimum-idle: 5
        connection-timeout: 30000
        idle-timeout: 600000
        max-lifetime: 1800000
```

> If `pool` is not specified, Routemate falls back to Spring Boot's default HikariCP settings.

> **Logging:** HikariCP writes its own log lines for the pools Routemate creates. For example, when a pool starts
> with `minimumIdle` above 0, HikariCP 5.1.0 logs its first connection at INFO as
> `HikariPool-1 - Added connection <connection>`. That is the default for the pools Routemate creates: read replicas,
> including those added at runtime, default to `minimum-idle: 10` even when `pool` is omitted, and the write
> DataSource keeps HikariCP's default, which equals its maximum pool size. Some drivers include the JDBC URL and the
> user name in that text (H2 does). If that is a concern, raise the `com.zaxxer.hikari` logger to WARN, for example
> with `logging.level.com.zaxxer.hikari: WARN`. HikariCP's own warnings and errors can still contain driver error
> messages.

### Usage

Simply use Spring's standard `@Transactional` annotation. Routemate handles the rest.

```java
@Service
public class UserService {

    private final UserRepository userRepository;

    // Routes to Master (Write)
    @Transactional
    public User createUser(String name) {
        return userRepository.save(new User(name));
    }

    // Routes to Read Replica (Slave)
    @Transactional(readOnly = true)
    public Optional<User> getUser(Long id) {
        return userRepository.findById(id);
    }
}
```

## Runtime Management

Routemate registers a `DataSourceManager` bean that adds and removes read replicas while the application runs.
It is registered by default; set `routemate.management.enabled=false` to turn it off.

```java
dataSourceManager.addReadDataSource("slave-3", "jdbc:mysql://localhost:3310/mydb", "read_user3", "read_password3", 1);
dataSourceManager.removeReadDataSource("slave-3");
```

### HTTP Endpoints

Routemate can also expose `DataSourceManager` over HTTP:

* `POST /routemate/api/datasources` with a JSON body (`key`, `url`, `username`, `password`, `weight`)
* `DELETE /routemate/api/datasources/{key}`

These endpoints are **off by default**. They are registered only when all of the following hold, whether the
controller comes from the auto-configuration or from your application's component scan:

* `routemate.management.http.enabled` is `true`
* `routemate.enabled` and `routemate.management.enabled` are unset or `true`
* the application is a servlet (Spring MVC) web application; reactive (WebFlux) applications never get them

To turn them on:

```yaml
routemate:
  management:
    http:
      enabled: true
```

> **Security:** Routemate does not add authentication to these endpoints. Before you turn them on, use your
> application's security configuration so that only administrators can call them.
> Anyone who can call them can make the server connect to the JDBC URL in the request, and any host the server
> can reach is a possible target. Restrict which hosts the server may connect to in your application or network as well.
> Spring's own DEBUG logging (for example the `org.springframework.web` loggers) can record details of these requests,
> including values from the request body such as the password, so keep it off where these endpoints are enabled.

> The defaults in this section apply to versions **after** 1.0.1. In 1.0.1, the HTTP endpoints are registered by default.
