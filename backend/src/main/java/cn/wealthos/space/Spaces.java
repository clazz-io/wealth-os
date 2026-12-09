package cn.wealthos.space;

import cn.wealthos.identity.BearerAuthentication;
import java.util.List;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

@RestController
@RequestMapping("/api/v1/spaces")
class Spaces {
    record Space(UUID id, String name, String kind) {}
    private final JdbcTemplate jdbc;

    Spaces(JdbcTemplate jdbc) { this.jdbc = jdbc; }

    private void setPrincipal(UUID principal) {
        jdbc.queryForObject("select set_config('wealth.principal_id', ?, true)",
            String.class, principal.toString());
    }

    @GetMapping
    @Transactional(readOnly = true)
    public List<Space> list(@RequestAttribute(BearerAuthentication.PRINCIPAL) UUID principal) {
        setPrincipal(principal);
        return jdbc.query("select id,name,kind from wealth.space order by name,id",
            (rs, n) -> new Space(rs.getObject(1, UUID.class), rs.getString(2), rs.getString(3)));
    }

    @GetMapping("/{id}")
    @Transactional(readOnly = true)
    public Space detail(@RequestAttribute(BearerAuthentication.PRINCIPAL) UUID principal,
                        @PathVariable UUID id) {
        setPrincipal(principal);
        return jdbc.query("select id,name,kind from wealth.space where id = ?",
            (rs, n) -> new Space(rs.getObject(1, UUID.class), rs.getString(2), rs.getString(3)), id)
            .stream().findFirst().orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND));
    }
}
