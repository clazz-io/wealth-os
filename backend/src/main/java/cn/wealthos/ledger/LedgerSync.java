package cn.wealthos.ledger;

import static cn.wealthos.identity.BearerAuthentication.CREDENTIAL_DIGEST;
import cn.wealthos.space.SpaceAccess;
import java.time.LocalDate;
import java.util.*;
import org.springframework.http.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.databind.ObjectMapper;

@RestController
@RequestMapping("/api/v1/spaces/{space}")
class LedgerSync {
    private final LedgerChanges changes;
    private final SnapshotReader reader;

    LedgerSync(LedgerChanges changes, SnapshotReader reader) {
        this.changes = changes;
        this.reader = reader;
    }

    @GetMapping(value="/ledger-sync", produces=MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<byte[]> sync(@PathVariable UUID space, @RequestAttribute(CREDENTIAL_DIGEST) String digest,
            @RequestParam(required=false) Long after, @RequestParam(defaultValue="15") int waitSeconds)
            throws InterruptedException {
        if (waitSeconds < 0 || waitSeconds > 20 || (after != null && after < 0)) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST);
        }
        // Subscribe before checking the version to avoid missing a concurrent commit.
        // The virtual thread never holds a database connection while parked.
        byte[] data;
        if (after == null || waitSeconds == 0) {
            data = reader.read(space, digest, after);
        } else {
            reader.authorize(space, digest);
            try (var wait = changes.subscribe(space)) {
                data = reader.read(space, digest, after);
                if (data == null) {
                    wait.await(waitSeconds);
                    // Rebind auth and RLS even on timeout, revocation or a spurious wakeup.
                    data = reader.read(space, digest, after);
                }
            }
        }
        if (data == null) return ResponseEntity.noContent().build();
        return ResponseEntity.ok().contentType(MediaType.APPLICATION_JSON).body(data);
    }
}

@Service
class SnapshotReader {
    record Space(UUID id, String name, String kind) {}
    record Entry(String id, String sourceRef, LocalDate bookedOn, String label, String kind,
                 String reversesId, String reversedBy, List<Journal.Posting> postings, Map<String,String> metrics) {}
    record Snapshot(String contract, Space space, Reports.Report report, Collection<Entry> events) {}
    private static final int MAX_BYTES = 8 * 1024 * 1024;
    private final JdbcTemplate jdbc;
    private final SpaceAccess access;
    private final Reports reports;
    private final ObjectMapper json;

    SnapshotReader(JdbcTemplate jdbc, SpaceAccess access, Reports reports, ObjectMapper json) {
        this.jdbc = jdbc;
        this.access = access;
        this.reports = reports;
        this.json = json;
    }

    @Transactional(readOnly=true)
    public void authorize(UUID space, String digest) { access.version(space, digest); }

    @Transactional(readOnly=true, isolation=Isolation.REPEATABLE_READ)
    public byte[] read(UUID space, String digest, Long after) {
        long version = access.version(space, digest);
        if (after != null) {
            if (version == after) return null;
            if (version < after) throw new ResponseStatusException(HttpStatus.CONFLICT);
        }
        byte[] data = json.writeValueAsBytes(snapshot(space,digest));
        if (data.length > MAX_BYTES) throw oversized();
        return data;
    }

    Snapshot snapshot(UUID space, String digest) {
        var detail = jdbc.queryForObject("select name,kind from wealth.space where id=?",
            (rs,n) -> new Space(space,rs.getString(1),rs.getString(2)),space);
        // The wire format has a strict size limit. Bound materialization before serializing.
        if (jdbc.queryForObject("""
            select (select count(*) from wealth.posting where space_id=?) +
                   (select count(*) from wealth.account where space_id=?)
            """, Long.class, space, space) > 100000) throw oversized();
        Reports.Report report = reports.report(space,digest,null,null);
        Map<String,Entry> events = new LinkedHashMap<>();
        jdbc.query("""
            select e.id,e.source_ref,e.booked_on,coalesce(e.label,e.source_ref),e.kind,e.reverses_id,r.id,
                   p.account_id,p.amount_fen
            from wealth.event e join wealth.posting p on (p.space_id,p.event_id)=(e.space_id,e.id)
            left join wealth.event r on (r.space_id,r.reverses_id)=(e.space_id,e.id)
            where e.space_id=? and e.booked_on<=?
            order by e.booked_on desc,e.id desc,p.line_no
            """, rs -> {
                String id = rs.getString(1);
                Entry entry = events.get(id);
                if (entry == null) {
                    entry = new Entry(id,rs.getString(2),rs.getObject(3,LocalDate.class),rs.getString(4),
                        rs.getString(5),rs.getString(6),rs.getString(7),new ArrayList<>(),new TreeMap<>());
                    events.put(id,entry);
                }
                entry.postings().add(new Journal.Posting(rs.getString(8),rs.getString(9)));
            }, space, report.to());
        jdbc.query("""
            select event_id,metric,sum(delta) from wealth.metric_line
            where space_id=? and booked_on<=? and (not period or booked_on>=?)
            group by event_id,metric having sum(delta)<>0
            """, rs -> {
                events.get(rs.getString(1)).metrics().put(rs.getString(2),rs.getString(3));
            }, space, report.to(), report.from());
        return new Snapshot("wealthos.ledger.v1",detail,report,events.values());
    }

    private static ResponseStatusException oversized() {
        return new ResponseStatusException(HttpStatus.CONTENT_TOO_LARGE);
    }
}
