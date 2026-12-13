package cn.wealthos.statements;

import static cn.wealthos.identity.BearerAuthentication.CREDENTIAL_DIGEST;
import cn.wealthos.space.SpaceAccess;
import cn.wealthos.ledger.LedgerChanges;
import java.math.BigInteger;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.ObjectMapper;

@RestController
@RequestMapping("/api/v1/spaces/{space}/statements")
class Statements {
    record Review(Map<String,String> accounts) {}
    record Resolution(Map<String,String> accounts, Map<String,String> links, Map<String,String> replacements,
                      String reason, @tools.jackson.databind.annotation.JsonDeserialize(using=cn.wealthos.ledger.FenString.class) String version) {}
    record Receipt(String externalId, String eventId, boolean created, String counterAccountId) {}
    record Batch(UUID id, String provider, String reference, String accountId, LocalDate from, LocalDate to,
                 String openingFen, String closingFen, List<StatementCsv.Row> rows, List<Receipt> receipts) {}
    record Extra(String eventId, LocalDate bookedOn, String label, String amountFen) {}
    record Balances(BigInteger opening, BigInteger closing) {}
    record Reconciliation(String status, String version, String statementClosingFen, String ledgerClosingFen,
                          String openingDifferenceFen, String statementArithmeticDifferenceFen,
                          String differenceFen, String otherMovementFen, long otherCount, List<Extra> otherEvents) {}
    private final JdbcTemplate jdbc;
    private final SpaceAccess access;
    private final ObjectMapper json;
    private final LedgerChanges changes;

    Statements(JdbcTemplate jdbc, SpaceAccess access, ObjectMapper json, LedgerChanges changes) {
        this.changes = changes;
        this.jdbc = jdbc;
        this.access = access;
        this.json = json;
    }

    @PostMapping(consumes="text/plain")
    @Transactional
    public Batch stage(@PathVariable UUID space, @RequestAttribute(CREDENTIAL_DIGEST) String digest,
                       @RequestBody String csv) {
        access.bind(digest);
        var statement = StatementCsv.parse(csv);
        UUID id = jdbc.queryForObject("select wealth.stage_statement(?,?,?,?,?,?,?::bigint,?::bigint,?::jsonb)",
            UUID.class, space, statement.provider(), statement.reference(), statement.accountId(), statement.from(),
            statement.to(), statement.openingFen(), statement.closingFen(), json.writeValueAsString(statement.rows()));
        return batch(space,id);
    }

    @GetMapping("/{id}")
    @Transactional(readOnly=true)
    public Batch get(@PathVariable UUID space, @PathVariable UUID id, @RequestAttribute(CREDENTIAL_DIGEST) String digest) {
        access.bind(digest);
        return batch(space,id);
    }

    @PostMapping("/{id}/confirm")
    @Transactional
    public Batch confirm(@PathVariable UUID space, @PathVariable UUID id,
                         @RequestAttribute(CREDENTIAL_DIGEST) String digest, @RequestBody Review review) {
        access.bind(digest);
        if (review.accounts() == null || review.accounts().size() > 500 || review.accounts().values().stream()
                .anyMatch(code -> code == null || !code.matches("[A-Za-z0-9_-]{1,64}"))) {
            throw new ResponseStatusException(HttpStatus.UNPROCESSABLE_ENTITY);
        }
        jdbc.queryForObject("select wealth.confirm_statement(?,?,?::jsonb)",String.class,
            space,id,json.writeValueAsString(review.accounts()));
        changes.afterCommit(space);
        return batch(space,id);
    }

    @PostMapping("/{id}/resolve")
    @Transactional
    public Batch resolve(@PathVariable UUID space, @PathVariable UUID id,
                         @RequestAttribute(CREDENTIAL_DIGEST) String digest, @RequestBody Resolution review) {
        access.bind(digest);
        if (!validMap(review.accounts()) || !validMap(review.links()) || !validMap(review.replacements())
            || (review.links().isEmpty() && review.replacements().isEmpty())
            || review.version()==null || !review.version().matches("0|[1-9][0-9]{0,18}")) {
            throw new ResponseStatusException(HttpStatus.UNPROCESSABLE_ENTITY);
        }
        jdbc.queryForObject("select wealth.resolve_statement(?,?,?::jsonb,?::jsonb,?::jsonb,?,?::bigint)",String.class,
            space,id,json.writeValueAsString(review.accounts()),json.writeValueAsString(review.links()),
            json.writeValueAsString(review.replacements()),review.reason(),review.version());
        changes.afterCommit(space);
        return batch(space,id);
    }

    private static boolean validMap(Map<String,String> values) {
        return values!=null && values.size()<=500 && values.values().stream()
            .allMatch(code -> code!=null && code.matches("[A-Za-z0-9_-]{1,64}"));
    }

    @ExceptionHandler(StatementCsv.Invalid.class)
    ResponseEntity<Map<String,String>> invalidCsv(StatementCsv.Invalid error) {
        return ResponseEntity.unprocessableContent().body(Map.of("detail",error.getMessage()));
    }

    private Batch batch(UUID space, UUID id) {
        return jdbc.query("""
            select id,provider,statement_ref,account_id,starts_on,ends_on,opening_fen,closing_fen,rows,receipts
            from wealth.statement_import where space_id=? and id=?
            """, (rs,n) -> new Batch(rs.getObject(1,UUID.class),rs.getString(2),rs.getString(3),rs.getString(4),
                rs.getObject(5,LocalDate.class),rs.getObject(6,LocalDate.class),rs.getString(7),rs.getString(8),
                json.readValue(rs.getString(9),new TypeReference<List<StatementCsv.Row>>() {}),
                rs.getString(10) == null ? null : json.readValue(rs.getString(10),new TypeReference<List<Receipt>>() {})),
            space,id).stream().findFirst().orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND));
    }

    @GetMapping("/{id}/reconciliation")
    @Transactional(readOnly=true,isolation=Isolation.REPEATABLE_READ)
    public Reconciliation reconcile(@PathVariable UUID space, @PathVariable UUID id,
                                    @RequestAttribute(CREDENTIAL_DIGEST) String digest) {
        long version = access.version(space,digest);
        Batch batch = batch(space,id);
        if (batch.receipts() == null) throw new ResponseStatusException(HttpStatus.CONFLICT);
        Balances ledger = jdbc.queryForObject("""
            select
                case when a.opening_on <= ? and a.opening_fen=coalesce(sum(l.fen) filter
                    (where l.economic_kind='OPENING' and l.booked_on <= ?),0)
                    and count(*) filter (where l.booked_on<a.opening_on and l.economic_kind<>'OPENING')=0
                    then coalesce(sum(l.fen) filter (where l.booked_on < ?
                        or (l.booked_on=? and l.economic_kind='OPENING')),0) end,
                coalesce(sum(l.fen),0)
            from wealth.account a left join wealth.ledger_line l on a.space_id=l.space_id
                and a.id=l.account_id and l.booked_on<=?
            where a.space_id=? and a.id=? group by a.space_id,a.id
            """,(rs,n) -> new Balances(rs.getString(1)==null ? null : new BigInteger(rs.getString(1)),
                new BigInteger(rs.getString(2))),batch.from(),batch.from(),batch.from(),batch.from(),batch.to(),space,batch.accountId());
        List<String> matched = batch.receipts().stream().map(Receipt::eventId).toList();
        BigInteger movement = batch.rows().stream().map(row -> new BigInteger(row.amountFen())).reduce(BigInteger.ZERO,BigInteger::add);
        BigInteger statementClosing = new BigInteger(batch.closingFen());
        BigInteger statementOpening = new BigInteger(batch.openingFen());
        BigInteger arithmetic = statementOpening.add(movement).subtract(statementClosing);
        return jdbc.query("""
            with recursive chain(event_id) as (
                select jsonb_array_elements_text(?::jsonb)
                union
                select o.prior_event_id from wealth.observation o join chain c on o.event_id=c.event_id
                where o.space_id=? and o.prior_event_id is not null
            ), revised as (
                select u.id, u.reverses_id from wealth.event u join chain c on c.event_id=u.reverses_id
                join wealth.event e on e.space_id=u.space_id and e.id=u.reverses_id
                where u.space_id=? and e.booked_on=u.booked_on
                  and e.id not in (select jsonb_array_elements_text(?::jsonb))
            )
            select l.event_id,l.booked_on,l.label,sum(l.fen),count(*) over()
            from wealth.ledger_line l
            where l.space_id=? and l.account_id=? and l.booked_on between ? and ?
                -- Opening is not a statement movement. A date correction also leaves a
                -- zero-net old-day pair; do not hide any ordinary or unmatched movement.
                and not (l.economic_kind='OPENING' and (l.booked_on=? or exists (
                    select 1 from wealth.ledger_line z where z.space_id=l.space_id and z.account_id=l.account_id
                      and z.economic_kind='OPENING' and z.booked_on=l.booked_on having sum(z.fen)=0
                )))
                and l.event_id not in (select jsonb_array_elements_text(?::jsonb))
                and l.event_id not in (select id from revised union select reverses_id from revised)
            group by l.event_id,l.booked_on,l.label having sum(l.fen)<>0
            order by l.booked_on,l.event_id limit 100
            """,rs -> {
                var items = new ArrayList<Extra>();
                long count = 0;
                while (rs.next()) {
                    count = rs.getLong(5);
                    items.add(new Extra(rs.getString(1),rs.getObject(2,LocalDate.class),rs.getString(3),rs.getString(4)));
                }
                boolean reconciled = statementClosing.equals(ledger.closing()) && differenceFree(ledger,statementOpening,arithmetic,count);
                return new Reconciliation(ledger.opening()==null ? "OPENING_UNKNOWN" : reconciled ? "MATCHED" : "DIFFERENCE",
                    Long.toString(version),batch.closingFen(),ledger.opening()==null ? null : ledger.closing().toString(),
                    openingDelta(ledger,statementOpening),arithmetic.toString(),closingDelta(ledger,statementClosing),
                    ledger.opening()==null ? null : ledger.closing().subtract(ledger.opening()).subtract(movement).toString(),
                    count,items);
            },json.writeValueAsString(matched),space,space,json.writeValueAsString(matched),
              space,batch.accountId(),batch.from(),batch.to(),batch.from(),json.writeValueAsString(matched));
    }

    private static boolean differenceFree(Balances ledger, BigInteger opening, BigInteger arithmetic, long extras) {
        return opening.equals(ledger.opening()) && arithmetic.signum()==0 && extras==0;
    }

    private static String openingDelta(Balances ledger, BigInteger opening) {
        return ledger.opening()==null ? null : ledger.opening().subtract(opening).toString();
    }

    private static String closingDelta(Balances ledger, BigInteger closing) {
        return ledger.opening()==null ? null : ledger.closing().subtract(closing).toString();
    }
}
