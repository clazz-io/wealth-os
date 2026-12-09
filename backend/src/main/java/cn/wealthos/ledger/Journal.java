package cn.wealthos.ledger;

import static cn.wealthos.identity.BearerAuthentication.CREDENTIAL_DIGEST;
import cn.wealthos.space.SpaceAccess;
import java.sql.SQLException;
import java.time.LocalDate;
import java.util.List;
import java.util.UUID;
import org.springframework.dao.DataAccessException;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.annotation.JsonDeserialize;

@RestController
@RequestMapping("/api/v1/spaces/{space}")
class Journal {
    record Account(String id, String label, String group, LocalDate openingOn, @JsonDeserialize(using=FenString.class) String openingFen) {}
    record Posting(String accountId, @JsonDeserialize(using=FenString.class) String amountFen) {}
    record Entry(String sourceRef, LocalDate bookedOn, String label, String kind, List<Posting> postings) {}
    record Reversal(String sourceRef, LocalDate bookedOn, String label, String originalId) {}
    record Receipt(String id, boolean created) {}
    record Event(String id, String sourceRef, LocalDate bookedOn, String label, String kind,
                 String reversesId, String reversedBy, List<Posting> postings) {}
    private final JdbcTemplate jdbc;
    private final SpaceAccess access;
    private final ObjectMapper json;

    Journal(JdbcTemplate jdbc, SpaceAccess access, ObjectMapper json) {
        this.jdbc = jdbc;
        this.access = access;
        this.json = json;
    }

    @GetMapping("/accounts")
    @Transactional(readOnly=true)
    public List<Account> accounts(@PathVariable UUID space, @RequestAttribute(CREDENTIAL_DIGEST) String digest) {
        access.version(space, digest);
        return jdbc.query("""
            select id,coalesce(label,id),report_group,opening_on,opening_fen from wealth.account
            where space_id=? order by id
            """, (rs,n) -> new Account(rs.getString(1),rs.getString(2),rs.getString(3),
                rs.getObject(4, LocalDate.class),rs.getString(5)),space);
    }

    @PostMapping("/accounts")
    @Transactional
    public ResponseEntity<Receipt> register(@PathVariable UUID space, @RequestAttribute(CREDENTIAL_DIGEST) String digest,
                                            @RequestBody Account account) {
        access.bind(digest);
        if (account.id() == null || account.group() == null || (account.openingFen() != null &&
                !account.openingFen().matches("0|-?[1-9][0-9]{0,18}"))) throw invalid();
        boolean created = Boolean.TRUE.equals(jdbc.queryForObject(
            "select wealth.register_account(?,?,?,?,?,cast(? as bigint))", Boolean.class,space,account.id(),
            account.label(),account.group(),account.openingOn(),account.openingFen()));
        return receipt(new Receipt(account.id(),created));
    }

    @PostMapping("/events")
    @Transactional
    public ResponseEntity<Receipt> post(@PathVariable UUID space, @RequestAttribute(CREDENTIAL_DIGEST) String digest,
                                         @RequestBody Entry entry) {
        access.bind(digest);
        if (!("JOURNAL".equals(entry.kind()) || "OPENING".equals(entry.kind())) ||
                entry.postings() == null || entry.postings().size() < 2 || entry.postings().size() > 100) throw invalid();
        return write(space,entry.sourceRef(),entry.bookedOn(),entry.label(),entry.kind(),null,
            json.writeValueAsString(entry.postings()));
    }

    @PostMapping("/reversals")
    @Transactional
    public ResponseEntity<Receipt> reverse(@PathVariable UUID space, @RequestAttribute(CREDENTIAL_DIGEST) String digest,
                                            @RequestBody Reversal reversal) {
        access.bind(digest);
        return write(space,reversal.sourceRef(),reversal.bookedOn(),reversal.label(),"REVERSAL",reversal.originalId(),null);
    }

    private ResponseEntity<Receipt> write(UUID space, String ref, LocalDate day, String label, String kind,
                                          String original, String lines) {
        Receipt result = jdbc.queryForObject("select * from wealth.post_event(?,?,?,?,?,?,?::jsonb)",
            (rs,n) -> new Receipt(rs.getString(1),rs.getBoolean(2)),space,ref,day,label,kind,original,lines);
        return receipt(result);
    }

    private static ResponseEntity<Receipt> receipt(Receipt result) {
        return ResponseEntity.status(result.created() ? 201 : 200).body(result);
    }

    @GetMapping("/events")
    @Transactional(readOnly=true, isolation=org.springframework.transaction.annotation.Isolation.REPEATABLE_READ)
    public Event detail(@PathVariable UUID space, @RequestParam String eventId,
                        @RequestAttribute(CREDENTIAL_DIGEST) String digest, @RequestParam(required=false) Long version) {
        access.checkVersion(access.version(space,digest),version);
        var postings = jdbc.query("select account_id,amount_fen from wealth.posting where space_id=? and event_id=? order by line_no",
            (rs,n) -> new Posting(rs.getString(1),rs.getString(2)),space,eventId);
        return jdbc.query("""
            select e.id,e.source_ref,e.booked_on,coalesce(e.label,e.source_ref),e.kind,e.reverses_id,r.id
            from wealth.event e left join wealth.event r on r.space_id=e.space_id and r.reverses_id=e.id
            where e.space_id=? and e.id=?
            """,(rs,n) -> new Event(rs.getString(1),rs.getString(2),rs.getObject(3,LocalDate.class),
                rs.getString(4),rs.getString(5),rs.getString(6),rs.getString(7),postings),space,eventId)
            .stream().findFirst().orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND));
    }

    private static ResponseStatusException invalid() { return new ResponseStatusException(HttpStatus.UNPROCESSABLE_ENTITY); }

    @ExceptionHandler(DataAccessException.class)
    ResponseEntity<Void> handleDatabaseError(DataAccessException error) {
        for (Throwable cause=error; cause!=null; cause=cause.getCause()) {
            if (cause instanceof SQLException sql) {
                int status = switch (sql.getSQLState()) {
                    case "WX403" -> 403;
                    case "WX404" -> 404;
                    case "WX409" -> 409;
                    case "WX422","22003","22P02","23514" -> 422;
                    default -> 500;
                };
                if (status != 500) return ResponseEntity.status(status).build();
            }
        }
        throw error;
    }
}
