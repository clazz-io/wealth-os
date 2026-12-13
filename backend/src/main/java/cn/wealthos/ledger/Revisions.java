package cn.wealthos.ledger;

import static cn.wealthos.identity.BearerAuthentication.CREDENTIAL_DIGEST;
import cn.wealthos.space.SpaceAccess;
import java.time.LocalDate;
import java.util.List;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.databind.annotation.JsonDeserialize;
import tools.jackson.databind.ObjectMapper;

@RestController
@RequestMapping("/api/v1/spaces/{space}")
class Revisions {
    record Declaration(UUID commandId, String accountId, LocalDate openingOn,
                       @JsonDeserialize(using=FenString.class) String openingFen, String reason,
                       @JsonDeserialize(using=FenString.class) String version) {}
    record Revision(UUID commandId, LocalDate previousOn, String previousFen, LocalDate openingOn,
                    String openingFen, String reason, String[] eventIds, String baseVersion) {}
    record Observation(UUID batchId, String provider, String reference, String accountId, String externalId,
                       String eventId, String priorEventId, String reason, String amountFen, String label) {}
    record ChannelLine(String accountId, String externalId, LocalDate bookedOn, String label,
                       @JsonDeserialize(using=FenString.class) String amountFen, String eventId) {}
    record ChannelImport(String provider, String reason, List<ChannelLine> rows,
                         @JsonDeserialize(using=FenString.class) String version) {}

    private final ObjectMapper json;
    private final JdbcTemplate jdbc;
    private final SpaceAccess access;
    private final LedgerChanges changes;

    Revisions(JdbcTemplate jdbc, SpaceAccess access, LedgerChanges changes,ObjectMapper json) {
        this.json=json;
        this.jdbc=jdbc;
        this.access=access;
        this.changes=changes;
    }

    @PostMapping("/openings")
    @Transactional
    public Journal.Receipt declare(@PathVariable UUID space, @RequestAttribute(CREDENTIAL_DIGEST) String digest,
                                    @RequestBody Declaration request) {
        access.bind(digest);
        if (request.openingFen()==null || !request.openingFen().matches("0|-?[1-9][0-9]{0,18}")
                || request.version()==null || !request.version().matches("0|[1-9][0-9]{0,18}")) {
            throw new ResponseStatusException(HttpStatus.UNPROCESSABLE_ENTITY);
        }
        boolean created=Boolean.TRUE.equals(jdbc.queryForObject("""
            select wealth.declare_opening(?,?,?,?,?::bigint,?,?::bigint)
            """,Boolean.class,space,request.commandId(),request.accountId(),request.openingOn(),request.openingFen(),
            request.reason(),request.version()));
        if (created) changes.afterCommit(space);
        return new Journal.Receipt(request.commandId().toString(),created);
    }

    @GetMapping("/openings")
    @Transactional(readOnly=true,isolation=org.springframework.transaction.annotation.Isolation.REPEATABLE_READ)
    public List<Revision> openings(@PathVariable UUID space, @RequestAttribute(CREDENTIAL_DIGEST) String digest,
                                   @RequestParam String accountId) {
        access.version(space,digest);
        return jdbc.query("""
            select command_id,previous_on,previous_fen,opening_on,opening_fen,reason,evidence,base_version
            from wealth.opening_revision where space_id=? and account_id=? order by base_version desc
            """,(rs,n)->new Revision(rs.getObject(1,UUID.class),rs.getObject(2,LocalDate.class),rs.getString(3),
                rs.getObject(4,LocalDate.class),rs.getString(5),rs.getString(6),(String[])rs.getArray(7).getArray(),
                rs.getString(8)),space,accountId);
    }

    @PostMapping("/observations")
    @Transactional
    public int attach(@PathVariable UUID space, @RequestAttribute(CREDENTIAL_DIGEST) String digest,
                      @RequestBody ChannelImport request) {
        access.bind(digest);
        if (request.version()==null || !request.version().matches("0|[1-9][0-9]{0,18}") ||
                request.rows()==null || request.rows().size()>500 || request.rows().stream().anyMatch(
                    row -> row==null || row.amountFen()==null || !row.amountFen().matches("-?[1-9][0-9]{0,18}"))) {
            throw new ResponseStatusException(HttpStatus.UNPROCESSABLE_ENTITY);
        }
        int added=jdbc.queryForObject("select wealth.attach_receipts(?,?,?,?::bigint,?::jsonb)",
            Integer.class,space,request.provider(),request.reason(),request.version(),json.writeValueAsString(request.rows()));
        if (added>0) changes.afterCommit(space);
        return added;
    }

    @GetMapping("/observations")
    @Transactional(readOnly=true,isolation=org.springframework.transaction.annotation.Isolation.REPEATABLE_READ)
    public List<Observation> observations(@PathVariable UUID space, @RequestAttribute(CREDENTIAL_DIGEST) String digest,
                                          @RequestParam String eventId, @RequestParam(required=false) Long version) {
        access.checkVersion(access.version(space,digest),version);
        return jdbc.query("""
            select b.id,b.provider,b.statement_ref,b.account_id,o.external_id,o.event_id,o.prior_event_id,
                   o.reason,line->>'amountFen',line->>'label'
            from wealth.observation o join wealth.statement_import b on (o.space_id,o.batch_id)=(b.space_id,b.id)
            cross join lateral jsonb_array_elements(b.rows) line
            where o.space_id=? and (o.event_id=? or o.prior_event_id=?) and line->>'externalId'=o.external_id
            union all
            select c.id,c.provider,'支付渠道',c.account_id,c.external_id,c.event_id,null,
                   c.reason,c.amount_fen::text,c.label from wealth.channel_receipt c where c.space_id=? and c.event_id=?
            order by 2,3,5
            """,(rs,n)->new Observation(rs.getObject(1,UUID.class),rs.getString(2),rs.getString(3),rs.getString(4),
                rs.getString(5),rs.getString(6),rs.getString(7),rs.getString(8),rs.getString(9),rs.getString(10)),
                space,eventId,eventId,space,eventId);
    }
}
