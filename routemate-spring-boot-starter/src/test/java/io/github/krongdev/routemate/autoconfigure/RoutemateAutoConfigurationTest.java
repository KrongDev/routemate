package io.github.krongdev.routemate.autoconfigure;

import io.github.krongdev.routemate.core.routing.DataSourceRouter;
import io.github.krongdev.routemate.management.DataSourceManagementController;
import io.github.krongdev.routemate.management.DataSourceManager;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.autoconfigure.http.HttpMessageConvertersAutoConfiguration;
import org.springframework.boot.autoconfigure.jackson.JacksonAutoConfiguration;
import org.springframework.boot.autoconfigure.web.servlet.WebMvcAutoConfiguration;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.boot.test.context.runner.WebApplicationContextRunner;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.ComponentScan;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.context.WebApplicationContext;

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
    @ComponentScan(basePackageClasses = DataSourceManagementController.class)
    static class ManagementPackageScanConfiguration {
    }
}
