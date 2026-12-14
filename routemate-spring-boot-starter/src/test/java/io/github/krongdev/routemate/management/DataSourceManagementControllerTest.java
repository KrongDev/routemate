package io.github.krongdev.routemate.management;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import io.github.krongdev.routemate.autoconfigure.RoutemateAutoConfiguration;
import io.github.krongdev.routemate.core.routing.DataSourceRouter;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.autoconfigure.http.HttpMessageConvertersAutoConfiguration;
import org.springframework.boot.autoconfigure.jackson.JacksonAutoConfiguration;
import org.springframework.boot.autoconfigure.web.servlet.WebMvcAutoConfiguration;
import org.springframework.boot.test.context.runner.WebApplicationContextRunner;
import org.springframework.http.MediaType;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.context.WebApplicationContext;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Error responses of the HTTP management endpoints. This class must not declare configuration classes:
 * other tests component-scan this package.
 */
class DataSourceManagementControllerTest {

    private static final String MARKER = "routemate-marker";
    private static final String DATASOURCES_PATH = "/routemate/api/datasources";

    private final WebApplicationContextRunner webContextRunner = new WebApplicationContextRunner()
            .withConfiguration(AutoConfigurations.of(
                    RoutemateAutoConfiguration.class,
                    JacksonAutoConfiguration.class,
                    HttpMessageConvertersAutoConfiguration.class,
                    WebMvcAutoConfiguration.class))
            .withPropertyValues(
                    "spring.datasource.url=jdbc:h2:mem:routemate-controller-write",
                    "routemate.health-check.enabled=false",
                    "routemate.management.http.enabled=true",
                    "routemate.pool-template.connection-timeout=250",
                    "routemate.pool-template.maximum-pool-size=1",
                    "routemate.pool-template.minimum-idle=1",
                    "routemate.reads.r1.url=jdbc:h2:mem:routemate-controller-r1");

    private final Logger controllerLogger = (Logger) LoggerFactory.getLogger(DataSourceManagementController.class);
    private final ListAppender<ILoggingEvent> controllerAppender = new ListAppender<>();
    private Level previousControllerLevel;

    private final Logger managerLogger = (Logger) LoggerFactory.getLogger(DataSourceManager.class);
    private final ListAppender<ILoggingEvent> managerAppender = new ListAppender<>();
    private Level previousManagerLevel;

    @BeforeEach
    void setUp() {
        previousControllerLevel = controllerLogger.getLevel();
        controllerLogger.setLevel(Level.DEBUG);
        controllerAppender.start();
        controllerLogger.addAppender(controllerAppender);

        previousManagerLevel = managerLogger.getLevel();
        managerLogger.setLevel(Level.DEBUG);
        managerAppender.start();
        managerLogger.addAppender(managerAppender);
    }

    @AfterEach
    void tearDown() {
        controllerLogger.detachAppender(controllerAppender);
        controllerLogger.setLevel(previousControllerLevel);
        managerLogger.detachAppender(managerAppender);
        managerLogger.setLevel(previousManagerLevel);
    }

    @Test
    @DisplayName("POST with a blank key answers 400 with a fixed body")
    void blankKeyAnswersBadRequest() {
        webContextRunner.run(context -> {
            mockMvc(context).perform(post(DATASOURCES_PATH)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(addRequestJson(" ", "jdbc:h2:mem:routemate-controller-blank")))
                    .andExpect(status().isBadRequest())
                    .andExpect(content().string("Invalid request"));

            assertControllerLoggedOnlyExceptionType(IllegalArgumentException.class);
        });
    }

    @Test
    @DisplayName("POST with a key that is already registered answers 409 with a fixed body")
    void registeredKeyAnswersConflict() {
        webContextRunner.run(context -> {
            mockMvc(context).perform(post(DATASOURCES_PATH)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(addRequestJson("r1", "jdbc:h2:mem:routemate-controller-r1-again")))
                    .andExpect(status().isConflict())
                    .andExpect(content().string("Conflict with the current read DataSources"));

            assertControllerLoggedOnlyExceptionType(IllegalStateException.class);
        });
    }

    @Test
    @DisplayName("POST with a URL that fails to connect answers 500 with a fixed body and logs no driver message")
    void failedConnectionAnswersServerErrorWithoutDriverMessage() {
        webContextRunner.run(context -> {
            // H2 refuses to create a missing in-memory database with IFEXISTS=TRUE and names it in the SQLException
            MvcResult result = mockMvc(context).perform(post(DATASOURCES_PATH)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(addRequestJson("r2", "jdbc:h2:mem:" + MARKER + "-http;IFEXISTS=TRUE")))
                    .andExpect(status().isInternalServerError())
                    .andExpect(content().string("Failed to update read DataSources"))
                    .andReturn();

            assertThat(result.getResponse().getContentAsString()).doesNotContain(MARKER);
            assertThat(context.getBean(DataSourceRouter.class).getReadDataSourceKeys()).containsExactly("r1");
            assertControllerLoggedOnlyExceptionType(RuntimeException.class);
            assertThat(managerAppender.list).isNotEmpty();
            assertNoEventCarriesMarkerOrThrowable(managerAppender.list);
        });
    }

    @Test
    @DisplayName("POST with a malformed JSON body answers 400 with a fixed body and logs none of the body")
    void malformedJsonAnswersBadRequestWithoutLoggingBody() {
        webContextRunner.run(context -> {
            mockMvc(context).perform(post(DATASOURCES_PATH)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("{\"password\":\"" + MARKER + "-xyz\","))
                    .andExpect(status().isBadRequest())
                    .andExpect(content().string("Invalid request"));

            assertControllerLoggedOnlyExceptionType(HttpMessageNotReadableException.class);
        });
    }

    @Test
    @DisplayName("POST with a JSON value of the wrong type answers 400 with a fixed body and logs none of the body")
    void mistypedJsonValueAnswersBadRequestWithoutLoggingBody() {
        webContextRunner.run(context -> {
            // Jackson quotes a value it cannot convert in its error message
            mockMvc(context).perform(post(DATASOURCES_PATH)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("{\"key\":\"r2\",\"weight\":\"" + MARKER + "-xyz\"}"))
                    .andExpect(status().isBadRequest())
                    .andExpect(content().string("Invalid request"));

            assertControllerLoggedOnlyExceptionType(HttpMessageNotReadableException.class);
        });
    }

    @Test
    @DisplayName("DELETE of the WRITE key answers 400 with a fixed body")
    void deletingWriteKeyAnswersBadRequest() {
        webContextRunner.run(context -> {
            mockMvc(context).perform(delete(DATASOURCES_PATH + "/WRITE"))
                    .andExpect(status().isBadRequest())
                    .andExpect(content().string("Invalid request"));

            assertControllerLoggedOnlyExceptionType(IllegalArgumentException.class);
        });
    }

    private void assertControllerLoggedOnlyExceptionType(Class<? extends Exception> exceptionType) {
        assertThat(controllerAppender.list)
                .singleElement()
                .satisfies(event -> {
                    assertThat(event.getLevel()).isEqualTo(Level.WARN);
                    assertThat(event.getFormattedMessage()).endsWith(": " + exceptionType.getName());
                });
        assertNoEventCarriesMarkerOrThrowable(controllerAppender.list);
    }

    private static void assertNoEventCarriesMarkerOrThrowable(List<ILoggingEvent> events) {
        assertThat(events).allSatisfy(event -> {
            assertThat(event.getFormattedMessage()).doesNotContain(MARKER);
            assertThat(event.getThrowableProxy()).isNull();
        });
    }

    private static MockMvc mockMvc(WebApplicationContext context) {
        return MockMvcBuilders.webAppContextSetup(context).build();
    }

    private static String addRequestJson(String key, String url) {
        return "{\"key\":\"" + key + "\",\"url\":\"" + url + "\",\"username\":\"sa\",\"password\":\"\",\"weight\":1}";
    }
}
