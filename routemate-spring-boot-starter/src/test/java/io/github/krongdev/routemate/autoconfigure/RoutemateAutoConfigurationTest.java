package io.github.krongdev.routemate.autoconfigure;

import com.zaxxer.hikari.HikariDataSource;
import io.github.krongdev.routemate.core.balancer.LoadBalancer;
import io.github.krongdev.routemate.core.balancer.RandomLoadBalancer;
import io.github.krongdev.routemate.core.balancer.RoundRobinLoadBalancer;
import io.github.krongdev.routemate.core.balancer.WeightedRoundRobinLoadBalancer;
import io.github.krongdev.routemate.core.routing.DataSourceRouter;
import io.github.krongdev.routemate.management.DataSourceManagementController;
import io.github.krongdev.routemate.management.DataSourceManager;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.autoconfigure.http.HttpMessageConvertersAutoConfiguration;
import org.springframework.boot.autoconfigure.jackson.JacksonAutoConfiguration;
import org.springframework.boot.autoconfigure.web.servlet.WebMvcAutoConfiguration;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.boot.test.context.runner.ReactiveWebApplicationContextRunner;
import org.springframework.boot.test.context.runner.WebApplicationContextRunner;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.ComponentScan;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.FullyQualifiedAnnotationBeanNameGenerator;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.context.WebApplicationContext;

import javax.sql.DataSource;
import java.sql.Connection;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class RoutemateAutoConfigurationTest {

    private static final String DATASOURCES_PATH = "/routemate/api/datasources";

    private static final String[] COMMON_PROPERTIES = {
            "spring.datasource.url=jdbc:h2:mem:routemate-write",
            "routemate.health-check.enabled=false"
    };

    private final WebApplicationContextRunner webContextRunner = new WebApplicationContextRunner()
            .withConfiguration(AutoConfigurations.of(
                    RoutemateAutoConfiguration.class,
                    JacksonAutoConfiguration.class,
                    HttpMessageConvertersAutoConfiguration.class,
                    WebMvcAutoConfiguration.class))
            .withPropertyValues(COMMON_PROPERTIES);

    private final ApplicationContextRunner contextRunner = new ApplicationContextRunner()
            .withConfiguration(AutoConfigurations.of(RoutemateAutoConfiguration.class))
            .withPropertyValues(COMMON_PROPERTIES);

    @Test
    @DisplayName("Web application without configuration registers the manager but no HTTP management endpoint")
    void managementHttpEndpointsAreOffByDefault() {
        webContextRunner.run(context -> {
            assertThat(context).hasNotFailed();
            assertThat(context).hasSingleBean(DataSourceManager.class);
            assertThat(context).doesNotHaveBean(DataSourceManagementController.class);

            mockMvc(context).perform(post(DATASOURCES_PATH)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(addRequestJson("r2", "jdbc:h2:mem:routemate-default-r2")))
                    .andExpect(status().isNotFound());
        });
    }

    @Test
    @DisplayName("Enabled HTTP management endpoints remove and add read replicas")
    void managementHttpEndpointsRemoveAndAddReadReplicasWhenEnabled() {
        webContextRunner
                .withPropertyValues(
                        "routemate.management.http.enabled=true",
                        "routemate.reads.r1.url=jdbc:h2:mem:routemate-http-r1",
                        "routemate.reads.r1.driver-class-name=org.h2.Driver")
                .run(context -> {
                    DataSourceRouter router = context.getBean(DataSourceRouter.class);
                    MockMvc mockMvc = mockMvc(context);
                    assertThat(router.getReadDataSourceKeys()).containsExactly("r1");

                    mockMvc.perform(delete(DATASOURCES_PATH + "/r1"))
                            .andExpect(status().isOk());
                    assertThat(router.getReadDataSourceKeys()).doesNotContain("r1");

                    mockMvc.perform(post(DATASOURCES_PATH)
                                    .contentType(MediaType.APPLICATION_JSON)
                                    .content(addRequestJson("r2", "jdbc:h2:mem:routemate-http-r2")))
                            .andExpect(status().isOk());
                    assertThat(router.getReadDataSourceKeys()).containsExactly("r2");

                    // Close the pool the POST request opened
                    context.getBean(DataSourceManager.class).removeReadDataSource("r2");
                });
    }

    @Test
    @DisplayName("routemate.management.enabled=false registers neither the manager nor the controller")
    void managementDisabledRegistersNeitherManagerNorController() {
        webContextRunner
                .withPropertyValues(
                        "routemate.management.http.enabled=true",
                        "routemate.management.enabled=false")
                .run(context -> {
                    assertThat(context).hasNotFailed();
                    assertThat(context).doesNotHaveBean(DataSourceManager.class);
                    assertThat(context).doesNotHaveBean(DataSourceManagementController.class);
                });
    }

    @Test
    @DisplayName("routemate.management.enabled=false skips the controller even when the user defines a manager")
    void managementDisabledSkipsControllerEvenWithUserDefinedManager() {
        webContextRunner
                .withUserConfiguration(UserDataSourceManagerConfiguration.class)
                .withPropertyValues(
                        "routemate.management.http.enabled=true",
                        "routemate.management.enabled=false")
                .run(context -> {
                    assertThat(context).hasNotFailed();
                    assertThat(context).hasSingleBean(DataSourceManager.class);
                    assertThat(context).doesNotHaveBean(DataSourceManagementController.class);
                });
    }

    @Test
    @DisplayName("Reactive web application registers the manager but never the controller")
    void reactiveWebApplicationDoesNotRegisterController() {
        new ReactiveWebApplicationContextRunner()
                .withConfiguration(AutoConfigurations.of(RoutemateAutoConfiguration.class))
                .withPropertyValues(COMMON_PROPERTIES)
                .withPropertyValues("routemate.management.http.enabled=true")
                .run(context -> {
                    assertThat(context).hasNotFailed();
                    assertThat(context).hasSingleBean(DataSourceManager.class);
                    assertThat(context).doesNotHaveBean(DataSourceManagementController.class);
                });
    }

    @Test
    @DisplayName("Non-web application never registers the controller")
    void nonWebApplicationDoesNotRegisterController() {
        contextRunner
                .withPropertyValues("routemate.management.http.enabled=true")
                .run(context -> {
                    assertThat(context).hasNotFailed();
                    assertThat(context).hasSingleBean(DataSourceManager.class);
                    assertThat(context).doesNotHaveBean(DataSourceManagementController.class);
                });
    }

    @Test
    @DisplayName("Component scan of the management package does not register the controller by default")
    void scannedControllerIsOffByDefault() {
        webContextRunner
                .withUserConfiguration(ManagementPackageScanConfiguration.class)
                .run(context -> {
                    assertThat(context).hasNotFailed();
                    assertThat(context).doesNotHaveBean(DataSourceManagementController.class);

                    mockMvc(context).perform(post(DATASOURCES_PATH)
                                    .contentType(MediaType.APPLICATION_JSON)
                                    .content(addRequestJson("r2", "jdbc:h2:mem:routemate-scan-r2")))
                            .andExpect(status().isNotFound());
                });
    }

    @Test
    @DisplayName("Component scan of the management package with HTTP enabled registers exactly one controller")
    void scannedControllerIsRegisteredOnceWhenHttpEnabled() {
        webContextRunner
                .withUserConfiguration(ManagementPackageScanConfiguration.class)
                .withPropertyValues("routemate.management.http.enabled=true")
                .run(context -> {
                    assertThat(context).hasNotFailed();
                    assertThat(context).hasSingleBean(DataSourceManagementController.class);
                });
    }

    @Test
    @DisplayName("Component scan with fully-qualified bean names and HTTP enabled registers exactly one working controller")
    void scannedControllerWithFullyQualifiedBeanNamesIsRegisteredOnce() {
        webContextRunner
                .withUserConfiguration(FullyQualifiedManagementPackageScanConfiguration.class)
                .withPropertyValues("routemate.management.http.enabled=true")
                .run(context -> {
                    assertThat(context).hasNotFailed();
                    assertThat(context).hasSingleBean(DataSourceManagementController.class);

                    mockMvc(context).perform(post(DATASOURCES_PATH)
                                    .contentType(MediaType.APPLICATION_JSON)
                                    .content(addRequestJson("r2", "jdbc:h2:mem:routemate-fqcn-r2")))
                            .andExpect(status().isOk());
                    assertThat(context.getBean(DataSourceRouter.class).getReadDataSourceKeys()).containsExactly("r2");

                    // Close the pool the POST request opened
                    context.getBean(DataSourceManager.class).removeReadDataSource("r2");
                });
    }

    @Test
    @DisplayName("Component scan of the management package skips the controller when management is disabled")
    void scannedControllerIsSkippedWhenManagementDisabled() {
        webContextRunner
                .withUserConfiguration(ManagementPackageScanConfiguration.class)
                .withPropertyValues(
                        "routemate.management.http.enabled=true",
                        "routemate.management.enabled=false")
                .run(context -> {
                    assertThat(context).hasNotFailed();
                    assertThat(context).doesNotHaveBean(DataSourceManagementController.class);
                });
    }

    @Test
    @DisplayName("Component scan of the management package skips the controller when Routemate is disabled")
    void scannedControllerIsSkippedWhenRoutemateDisabled() {
        webContextRunner
                .withUserConfiguration(ManagementPackageScanConfiguration.class)
                .withPropertyValues(
                        "routemate.management.http.enabled=true",
                        "routemate.enabled=false")
                .run(context -> {
                    assertThat(context).hasNotFailed();
                    assertThat(context).doesNotHaveBean(DataSourceManagementController.class);
                });
    }

    @Test
    @DisplayName("Unknown load-balance strategy fails startup and names the supported values")
    void unknownLoadBalanceStrategyFailsStartup() {
        contextRunner
                .withPropertyValues("routemate.routing.load-balance-strategy=weighted-roundrobin")
                .run(context -> {
                    assertThat(context).hasFailed();
                    assertThat(context.getStartupFailure())
                            .rootCause()
                            .isInstanceOf(IllegalArgumentException.class)
                            .hasMessage("Unknown routemate.routing.load-balance-strategy [weighted-roundrobin]. "
                                    + "Supported values: round-robin, random, weighted-round-robin");
                });
    }

    @Test
    @DisplayName("Empty load-balance strategy fails startup")
    void emptyLoadBalanceStrategyFailsStartup() {
        contextRunner
                .withPropertyValues("routemate.routing.load-balance-strategy=")
                .run(context -> {
                    assertThat(context).hasFailed();
                    assertThat(context.getStartupFailure())
                            .rootCause()
                            .isInstanceOf(IllegalArgumentException.class)
                            .hasMessageContaining("weighted-round-robin");
                });
    }

    @Test
    @DisplayName("Load-balance strategy is matched case-insensitively")
    void loadBalanceStrategyIsCaseInsensitive() {
        contextRunner
                .withPropertyValues("routemate.routing.load-balance-strategy=WEIGHTED-ROUND-ROBIN")
                .run(context -> {
                    assertThat(context).hasNotFailed();
                    assertThat(context).getBean(LoadBalancer.class)
                            .isExactlyInstanceOf(WeightedRoundRobinLoadBalancer.class);
                });
    }

    @Test
    @DisplayName("Round-robin is the default load-balance strategy")
    void defaultLoadBalanceStrategyIsRoundRobin() {
        contextRunner.run(context -> {
            assertThat(context).hasNotFailed();
            assertThat(context).getBean(LoadBalancer.class)
                    .isExactlyInstanceOf(RoundRobinLoadBalancer.class);
        });
    }

    @Test
    @DisplayName("A user-defined LoadBalancer bean is used without reading the strategy property")
    void userDefinedLoadBalancerIgnoresStrategyProperty() {
        contextRunner
                .withUserConfiguration(UserLoadBalancerConfiguration.class)
                .withPropertyValues("routemate.routing.load-balance-strategy=weighted-roundrobin")
                .run(context -> {
                    assertThat(context).hasNotFailed();
                    assertThat(context).getBean(LoadBalancer.class)
                            .isSameAs(context.getBean(UserLoadBalancerConfiguration.class).loadBalancer);
                });
    }

    @Test
    @DisplayName("Read replica without driver-class-name resolves the driver from its URL")
    void replicaWithoutDriverClassNameResolvesDriverFromUrl() {
        contextRunner
                .withPropertyValues("routemate.reads.r1.url=jdbc:h2:mem:routemate-no-driver-r1")
                .run(context -> {
                    assertThat(context).hasNotFailed();
                    DataSource replica = context.getBean(DataSourceRouter.class).getDataSource("r1");
                    assertThat(replica).isInstanceOf(HikariDataSource.class);
                    try (Connection connection = replica.getConnection()) {
                        assertThat(connection.isValid(1)).isTrue();
                    } finally {
                        ((HikariDataSource) replica).close();
                    }
                });
    }

    @Test
    @DisplayName("Read replica without url fails startup and names the replica")
    void replicaWithoutUrlFailsStartup() {
        contextRunner
                .withPropertyValues("routemate.reads.r1.username=sa")
                .run(context -> {
                    assertThat(context).hasFailed();
                    assertThat(context.getStartupFailure())
                            .rootCause()
                            .isInstanceOf(IllegalArgumentException.class)
                            .hasMessageContaining("r1")
                            .hasMessageContaining("url");
                });
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "routemate.reads[WRITE].url=jdbc:h2:mem:routemate-write-key",
            "routemate.reads.WRITE.url=jdbc:h2:mem:routemate-write-key"
    })
    @DisplayName("Read replica named WRITE fails startup")
    void replicaNamedWriteFailsStartup(String property) {
        contextRunner
                .withPropertyValues(property)
                .run(context -> {
                    assertThat(context).hasFailed();
                    assertThat(context.getStartupFailure())
                            .rootCause()
                            .isInstanceOf(IllegalArgumentException.class)
                            .hasMessageContaining("WRITE");
                });
    }

    private static MockMvc mockMvc(WebApplicationContext context) {
        return MockMvcBuilders.webAppContextSetup(context).build();
    }

    private static String addRequestJson(String key, String url) {
        return "{\"key\":\"" + key + "\",\"url\":\"" + url + "\",\"username\":\"sa\",\"password\":\"\",\"weight\":1}";
    }

    @Configuration(proxyBeanMethods = false)
    static class UserDataSourceManagerConfiguration {

        @Bean
        DataSourceManager userDataSourceManager(DataSourceRouter router) {
            return new DataSourceManager(router, null);
        }
    }

    @Configuration(proxyBeanMethods = false)
    static class UserLoadBalancerConfiguration {

        final LoadBalancer loadBalancer = new RandomLoadBalancer();

        @Bean
        LoadBalancer userLoadBalancer() {
            return loadBalancer;
        }
    }

    @Configuration(proxyBeanMethods = false)
    @ComponentScan(basePackageClasses = DataSourceManagementController.class)
    static class ManagementPackageScanConfiguration {
    }

    @Configuration(proxyBeanMethods = false)
    @ComponentScan(basePackageClasses = DataSourceManagementController.class,
            nameGenerator = FullyQualifiedAnnotationBeanNameGenerator.class)
    static class FullyQualifiedManagementPackageScanConfiguration {
    }
}
