package io.github.krongdev.routemate.management;

import lombok.Getter;
import lombok.Setter;
import org.springframework.context.annotation.Conditional;
import org.springframework.web.bind.annotation.*;
import org.springframework.http.ResponseEntity;

@RestController
@RequestMapping("/routemate/api/datasources")
@Conditional(ManagementHttpEndpointCondition.class)
public class DataSourceManagementController {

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
