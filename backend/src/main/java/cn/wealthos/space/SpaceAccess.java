package cn.wealthos.space;

import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;

@Component
public class SpaceAccess {
    private final JdbcTemplate jdbc;

    public SpaceAccess(JdbcTemplate jdbc) { this.jdbc = jdbc; }

    public void bind(String digest) {
        jdbc.queryForObject("select set_config('wealth.credential_digest', ?, true)", String.class, digest);
    }

    public void checkVersion(long actual, Long expected) {
        if (expected != null && actual != expected) throw new ResponseStatusException(HttpStatus.CONFLICT);
    }

    public long version(UUID space, String digest) {
        bind(digest);
        return jdbc.query("select ledger_version from wealth.space where id=?",
            (rs, n) -> rs.getLong(1), space).stream().findFirst()
            .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND));
    }
}
