package cn.wealthos.platform;

import org.springframework.dao.DataAccessException;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.bind.annotation.*;

@RestController
class Health {
    record Status(String status) {}
    private final JdbcTemplate jdbc;

    Health(JdbcTemplate jdbc) { this.jdbc = jdbc; }

    @GetMapping("/health/live")
    Status live() { return new Status("UP"); }

    @GetMapping("/health/ready")
    ResponseEntity<Status> ready() {
        try {
            if (Integer.valueOf(3).equals(jdbc.queryForObject(
                    "select version from wealth.schema_version", Integer.class))) {
                return ResponseEntity.ok(new Status("UP"));
            }
        } catch (DataAccessException ignored) {
            // The public probe discloses no connection details.
        }
        return ResponseEntity.status(503).body(new Status("DOWN"));
    }
}
