package io.github.krongdev.routemate.management;

import org.springframework.boot.autoconfigure.condition.AllNestedConditions;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;

/**
 * Matches when the HTTP management endpoints of {@link DataSourceManagementController} may be registered:
 * {@code routemate.enabled} and {@code routemate.management.enabled} are absent or {@code true},
 * {@code routemate.management.http.enabled} is {@code true}, and the application is a servlet (Spring MVC)
 * web application. The controller and its error handling are written for Spring MVC, so reactive (WebFlux)
 * applications never get the endpoints.
 * <p>
 * The condition is declared on the controller class and on the auto-configuration's bean method, so the
 * endpoints stay off when the application's component scan covers this package.
 */
public class ManagementHttpEndpointCondition extends AllNestedConditions {

    ManagementHttpEndpointCondition() {
        super(ConfigurationPhase.REGISTER_BEAN);
    }

    @ConditionalOnProperty(prefix = "routemate", name = "enabled", havingValue = "true", matchIfMissing = true)
    static class RoutemateEnabled {
    }

    @ConditionalOnProperty(prefix = "routemate.management", name = "enabled", havingValue = "true", matchIfMissing = true)
    static class ManagementEnabled {
    }

    @ConditionalOnProperty(prefix = "routemate.management.http", name = "enabled", havingValue = "true")
    static class ManagementHttpEnabled {
    }

    @ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
    static class ServletWebApplication {
    }
}
