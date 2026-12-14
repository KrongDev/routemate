package io.github.krongdev.routemate.management;

import lombok.Getter;
import lombok.Setter;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.annotation.Conditional;
import org.springframework.http.HttpStatus;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.web.bind.annotation.*;
import org.springframework.http.ResponseEntity;

@RestController
@RequestMapping("/routemate/api/datasources")
@Conditional(ManagementHttpEndpointCondition.class)
public class DataSourceManagementController {

    private static final Logger log = LoggerFactory.getLogger(DataSourceManagementController.class);

    private final DataSourceManager manager;

    public DataSourceManagementController(DataSourceManager manager) {
        this.manager = manager;
    }

    @PostMapping
    public ResponseEntity<String> addDataSource(@RequestBody AddDataSourceRequest request) {
        manager.addReadDataSource(
                request.getKey(),
                request.getUrl(),
                request.getUsername(),
                request.getPassword(),
                request.getWeight());
        return ResponseEntity.ok("DataSource added successfully");
    }

    @DeleteMapping("/{key}")
    public ResponseEntity<String> removeDataSource(@PathVariable("key") String key) {
        manager.removeReadDataSource(key);
        return ResponseEntity.ok("DataSource removed successfully");
    }

    // The handlers answer with fixed text and log the exception type only. The exception and its causes can
    // carry the JDBC URL, the user name or a driver message, which the servlet container would otherwise log.

    @ExceptionHandler(IllegalArgumentException.class)
    public ResponseEntity<String> handleInvalidRequest(IllegalArgumentException e) {
        log.warn("Rejected management request: {}", e.getClass().getName());
        return ResponseEntity.status(HttpStatus.BAD_REQUEST).body("Invalid request");
    }

    // A request body that cannot be read is an invalid request. Spring's default handling would log the parse
    // message, which can quote the request body, including the password field.
    @ExceptionHandler(HttpMessageNotReadableException.class)
    public ResponseEntity<String> handleUnreadableRequest(HttpMessageNotReadableException e) {
        log.warn("Rejected management request: {}", e.getClass().getName());
        return ResponseEntity.status(HttpStatus.BAD_REQUEST).body("Invalid request");
    }

    @ExceptionHandler(IllegalStateException.class)
    public ResponseEntity<String> handleConflict(IllegalStateException e) {
        log.warn("Rejected management request: {}", e.getClass().getName());
        return ResponseEntity.status(HttpStatus.CONFLICT).body("Conflict with the current read DataSources");
    }

    @ExceptionHandler(RuntimeException.class)
    public ResponseEntity<String> handleFailure(RuntimeException e) {
        log.warn("Failed management request: {}", e.getClass().getName());
        return ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR).body("Failed to update read DataSources");
    }

    @Setter
    @Getter
    public static class AddDataSourceRequest {
        private String key;
        private String url;
        private String username;
        private String password;
        private int weight = 1;

    }
}
