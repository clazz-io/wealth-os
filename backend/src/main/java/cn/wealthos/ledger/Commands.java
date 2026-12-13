package cn.wealthos.ledger;

import static cn.wealthos.identity.BearerAuthentication.CREDENTIAL_DIGEST;
import static cn.wealthos.ledger.Investment.*;
import cn.wealthos.ledger.Investment.Mapping;
import cn.wealthos.space.SpaceAccess;
import java.math.BigInteger;
import java.security.*;
import java.time.*;
import java.util.*;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.databind.ObjectMapper;

@RestController
@RequestMapping("/api/v1/spaces/{space}")
@Transactional
class Commands {
    private final Portfolio portfolio;
    private final JdbcTemplate db;
    private final ObjectMapper json;
    private final SpaceAccess access;
    private final LedgerChanges changes;

    Commands(Portfolio p,JdbcTemplate db,ObjectMapper json,SpaceAccess access,LedgerChanges changes) {
        this.portfolio=p; this.db=db; this.json=json; this.access=access; this.changes=changes;
    }
    private void lock(UUID s,String digest) {
        access.bind(digest);
        db.queryForObject("select wealth.begin_write(?)",UUID.class,s);
    }
    record Receipt(String version) {}
    private Receipt save(UUID s,String d,String kind,Object body) {
        String raw=json.writeValueAsString(body);
        if (!json.readTree(raw).equals(portfolio.latest(s,kind))) {
            db.queryForObject("select wealth.record_change(?,?,?::jsonb)",Long.class,s,kind,raw);
            changes.afterCommit(s);
        }
        return new Receipt(""+portfolio.version(s,d));
    }

    @PostMapping("/coverage")
    Receipt bind(@PathVariable UUID space,@RequestAttribute(CREDENTIAL_DIGEST) String digest,@RequestBody Coverage cover) {
        lock(space,digest);
        check(cover.producer()!=null && cover.scope()!=null && cover.producer().matches("[A-Za-z0-9_.:-]{1,80}") &&
            cover.scope().matches("[A-Za-z0-9_.:-]{1,80}") && cover.accounts()!=null &&
            !cover.accounts().isEmpty() && cover.accounts().size()<=100);
        key(cover.publicKey());
        var before=portfolio.coverage(space);
        Map<String,String> classes=new HashMap<>();
        db.query("select id,report_group from wealth.account where space_id=?",
            rs->{ classes.put(rs.getString(1),rs.getString(2)); },space);
        Set<String> ids=new HashSet<>(),subjects=new HashSet<>();
        for (Mapping m:cover.accounts()) {
            check(m!=null && m.id()!=null && !m.id().isBlank() && ids.add(m.id()));
            check("INVESTMENT".equals(classes.get(m.asset())) && subjects.add(m.asset()));
            if (m.debt()!=null) check("DEBT".equals(classes.get(m.debt())) && subjects.add(m.debt()));
        }
        // A new key cannot silently inherit a prior trusted history.
        if (before!=null && !(before.publicKey().equals(cover.publicKey()) && before.producer().equals(cover.producer())
            && before.scope().equals(cover.scope()) && before.accounts().size()==ids.size()
            && before.accounts().stream().allMatch(a->ids.contains(a.id())))) throw conflict();
        return save(space,digest,"coverage",cover);
    }

    private static ResponseStatusException conflict() { return new ResponseStatusException(HttpStatus.CONFLICT); }

    @PostMapping("/investments")
    Receipt publish(@PathVariable UUID space,@RequestAttribute(CREDENTIAL_DIGEST) String digest,@RequestBody Envelope input) {
        lock(space,digest);
        var facts=Investment.verify(input,portfolio.coverage(space));
        check(facts.path("demo").isBoolean() && facts.get("demo").asBoolean()==
            db.queryForObject("select demo from wealth.space where id=?",Boolean.class,space));
        String revision=text(facts,"revision");
        var previous=portfolio.latest(space,"investment");
        if (previous!=null) {
            var prior=previous.path("facts");
            if (whole(prior,"revision").compareTo(new BigInteger(revision))>=0) {
                String payload=db.query("""
                    select payload->>'payload' from wealth.revision
                    where space_id=? and domain='investment' and payload->>'revision'=?
                    """,(rs,n)->rs.getString(1),space,revision).stream().findFirst().orElse(null);
                if (!input.payload().equals(payload)) throw conflict();
                return new Receipt(""+portfolio.version(space,digest));
            }
            for (String field:List.of("knownAt","asOf"))
                if (Instant.parse(text(facts,field)).isBefore(Instant.parse(text(prior,field)))) throw conflict();
            for (String field:List.of("fxVersion","researchVersion")) {
                String a=text(facts,field),b=text(prior,field);
                if (amount(a) && amount(b) && new BigInteger(a).compareTo(new BigInteger(b))<0) throw conflict();
            }
            if (text(facts,"fxVersion").equals(text(prior,"fxVersion")) && !facts.path("fx").equals(prior.path("fx")))
                throw conflict();
        }
        var view=portfolio.compose(space,digest,null,facts);
        if (json.writeValueAsBytes(view).length>8*1024*1024) throw new ResponseStatusException(HttpStatus.CONTENT_TOO_LARGE);
        return save(space,digest,"investment",Map.of("facts",facts,"revision",revision,
            "payload",input.payload(),"signature",input.signature(),"manifest",view.manifest(),
            "coverage",view.coverage(),"point",view.history().getLast()));
    }

    @PostMapping("/plan")
    Receipt plan(@PathVariable UUID space,@RequestAttribute(CREDENTIAL_DIGEST) String digest,@RequestBody Portfolio.Plan plan) {
        lock(space,digest);
        try { YearMonth.parse(plan.month()); LocalDate.parse(plan.due()); }
        catch (RuntimeException e) { throw invalid(); }
        check(amount(plan.budgetFen()) && amount(plan.goalFen()) && amount(plan.reservedFen()) &&
            amount(plan.essentialFen()) && amount(plan.shockPct()) && new BigInteger(plan.shockPct()).compareTo(BigInteger.valueOf(100))<=0);
        return save(space,digest,"plan",plan);
    }

    record Draft(String version,String securityId,String note) {}
    @PostMapping("/review-drafts")
    Receipt draft(@PathVariable UUID space,@RequestAttribute(CREDENTIAL_DIGEST) String digest,@RequestBody Draft draft) {
        lock(space,digest);
        check(draft.securityId()!=null && draft.note()!=null && !draft.note().isBlank() && draft.note().length()<=500);
        var v=portfolio.read(space,digest,null);
        if (!v.version().equals(draft.version())) throw conflict();
        if (v.investment()!=null) for (var a:v.investment().path("accounts"))
            for (var p:a.path("positions"))
                if (draft.securityId().equals(p.path("securityId").asString(""))) return save(space,digest,"review",draft);
        throw invalid();
    }

    @GetMapping("/review-drafts")
    List<Draft> drafts(@PathVariable UUID space,@RequestAttribute(CREDENTIAL_DIGEST) String digest) {
        access.version(space,digest);
        return db.query("select payload::text from wealth.revision where space_id=? and domain='review' order by seq desc limit 100",
            (rs,n)->json.readValue(rs.getString(1),Draft.class),space);
    }

    record DeviceRequest(String label,String kind,int hours) {}
    record Issued(UUID id,String token) {}
    record Device(UUID id,String label,String kind,Instant expiresAt,boolean revoked) {}

    @PostMapping("/devices")
    Issued issue(@PathVariable UUID space,@RequestAttribute(CREDENTIAL_DIGEST) String digest,@RequestBody DeviceRequest request)
            throws NoSuchAlgorithmException {
        lock(space,digest);
        check(request.label()!=null && !request.label().isBlank() && request.label().length()<=60 &&
            ("READER".equals(request.kind()) || "DISPLAY".equals(request.kind())));
        byte[] bytes=new byte[32];
        new SecureRandom().nextBytes(bytes);
        String token=Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
        byte[] hash=MessageDigest.getInstance("SHA-256").digest(token.getBytes(java.nio.charset.StandardCharsets.US_ASCII));
        return new Issued(db.queryForObject("select wealth.add_device(?,?,?,?,?)",UUID.class,
            space,request.label(),request.kind(),request.hours(),hash),token);
    }

    @GetMapping("/devices")
    List<Device> list(@PathVariable UUID space,@RequestAttribute(CREDENTIAL_DIGEST) String digest) {
        lock(space,digest);
        return db.query("select id,label,kind,expires_at,revoked_at is not null from wealth.device where space_id=? order by expires_at desc",
            (rs,n)->new Device(rs.getObject(1,UUID.class),rs.getString(2),rs.getString(3),rs.getTimestamp(4).toInstant(),rs.getBoolean(5)),space);
    }

    @PostMapping("/devices/{id}/revoke")
    void revoke(@PathVariable UUID space,@PathVariable UUID id,@RequestAttribute(CREDENTIAL_DIGEST) String digest) {
        lock(space,digest);
        db.queryForObject("select wealth.revoke_device(?,?)",Object.class,space,id);
        changes.afterCommit(space);
    }
}
