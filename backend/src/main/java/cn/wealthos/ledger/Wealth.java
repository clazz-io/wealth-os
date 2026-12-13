package cn.wealthos.ledger;

import static cn.wealthos.identity.BearerAuthentication.CREDENTIAL_DIGEST;
import static cn.wealthos.ledger.Investment.*;
import cn.wealthos.ledger.Investment.Mapping;
import cn.wealthos.space.SpaceAccess;
import java.math.BigInteger;
import java.time.*;
import java.util.*;
import org.springframework.http.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.*;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

@RestController
class Wealth {
    private final Portfolio portfolio;
    private final LedgerChanges changes;
    private final ObjectMapper json;
    Wealth(Portfolio p,LedgerChanges c,ObjectMapper json) { portfolio=p; changes=c; this.json=json; }

    @GetMapping(value="/api/v1/spaces/{space}/wealth-sync",produces=MediaType.APPLICATION_JSON_VALUE)
    ResponseEntity<byte[]> sync(@PathVariable UUID space,@RequestAttribute(CREDENTIAL_DIGEST) String digest,
            @RequestParam(required=false) Long after,@RequestParam(defaultValue="15") int waitSeconds)
            throws InterruptedException {
        if (waitSeconds<0 || waitSeconds>20 || (after!=null && after<0))
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST);
        Portfolio.View view;
        if (after==null || waitSeconds==0) view=portfolio.read(space,digest,after);
        else {
            portfolio.version(space,digest);
            try (var signal=changes.subscribe(space)) {
                view=portfolio.read(space,digest,after);
                if (view==null) {
                    signal.await(waitSeconds);
                    view=portfolio.read(space,digest,after);
                }
            }
        }
        if (view==null) return ResponseEntity.noContent().build();
        byte[] bytes=json.writeValueAsBytes(view);
        if (bytes.length>8*1024*1024) throw new ResponseStatusException(HttpStatus.CONTENT_TOO_LARGE);
        return ResponseEntity.ok().contentType(MediaType.APPLICATION_JSON).body(bytes);
    }

    record Summary(String version,boolean demo,String period,String netFen,String availableFen,String surplusFen,boolean incomplete) {}
    @GetMapping("/api/v1/display")
    Summary panel(@RequestAttribute("display.space") UUID space,@RequestAttribute(CREDENTIAL_DIGEST) String digest) {
        var v=portfolio.read(space,digest,null);
        return new Summary(v.version(),v.demo(),v.ledger().report().to().toString(),v.netFen(),
            v.metric("liquid_assets"),v.metric("surplus"),!v.gaps().isEmpty());
    }
}

@Service
@Transactional(readOnly=true,isolation=Isolation.REPEATABLE_READ)
class Portfolio {
    private final JdbcTemplate db;
    private final ObjectMapper json;
    private final SpaceAccess access;
    private final SnapshotReader reader;
    Portfolio(JdbcTemplate db,ObjectMapper json,SpaceAccess access,SnapshotReader reader) {
        this.db=db; this.json=json; this.access=access; this.reader=reader;
    }

    record Point(String version,String asOf,String netFen,String ledger,String investment,
                 String investmentFen,String flowFen,String fxEffectFen,String surplusFen,String month,String cnFen,String hkFen,String usFen) {}
    record Plan(String month,String budgetFen,String goalFen,String reservedFen,String due,
                String essentialFen,String shockPct) {}
    record View(String contract,String version,SnapshotReader.Snapshot ledger,JsonNode investment,
                String assetsFen,String debtFen,String netFen,String bookCoveredFen,List<Mapping> coverage,
                List<String> gaps,Map<String,String> manifest,Plan plan,boolean demo,List<Point> history,Attribution.Allocation allocation,Attribution attribution) {
        String metric(String key) { return Portfolio.metric(ledger.report(),key); }
    }
    static String metric(Reports.Report report,String key) {
        for (var m:report.metrics()) if (m.metric().equals(key)) return m.amountFen();
        return null;
    }

    public long version(UUID s,String d) {
        long book=access.version(s,d);
        return book+db.queryForObject("select coalesce(max(seq),0) from wealth.revision where space_id=?",Long.class,s);
    }

    JsonNode latest(UUID space,String domain) {
        return db.query("select payload::text from wealth.revision where space_id=? and domain=? order by seq desc limit 1",
            (rs,n)->json.readTree(rs.getString(1)),space,domain).stream().findFirst().orElse(null);
    }
    Coverage coverage(UUID s) {
        var row=latest(s,"coverage");
        return row==null ? null : json.treeToValue(row,Coverage.class);
    }

    public View read(UUID s,String d,Long after) {
        return compose(s,d,after,null);
    }

    View compose(UUID s,String d,Long after,JsonNode overlay) {
        long v=version(s,d)+(overlay==null?0:1);
        if (after!=null) {
            if (v<after) throw new ResponseStatusException(HttpStatus.CONFLICT);
            if (v==after) return null;
        }
        var ledger=reader.snapshot(s,d);
        var revision=latest(s,"investment");
        var snapshot=overlay!=null ? overlay : revision==null ? null : revision.get("facts");
        var cover=coverage(s);
        List<Mapping> mapping=cover==null ? List.of() : cover.accounts();
        var report=ledger.report();
        var gaps=new ArrayList<String>();
        var balance=new HashMap<String,BigInteger>();
        for (var a:report.accounts()) {
            if (a.signedFen()!=null) balance.put(a.id(),new BigInteger(a.signedFen()));
            else gaps.add(a.name()+"期初未核实");
        }
        var manifest=new LinkedHashMap<String,String>();
        manifest.put("ledger",report.version());
        manifest.put("canPost",String.valueOf(db.queryForObject(
            "select can_post from wealth.membership where space_id=?",Boolean.class,s)));
        manifest.put("investment",snapshot==null?"":text(snapshot,"revision"));
        manifest.put("snapshot",snapshot==null?"":text(snapshot,"snapshotId"));
        manifest.put("research",snapshot==null?"":text(snapshot,"researchVersion"));
        manifest.put("fx",snapshot==null?"":text(snapshot,"fxVersion"));
        String net=metric(report,"net_worth"), debt=metric(report,"liabilities");
        String assets=net==null || debt==null ? null : add(net,debt);
        BigInteger covered=BigInteger.ZERO, coveredDebt=BigInteger.ZERO;
        boolean valid=net!=null && debt!=null;
        if (!valid) gaps.add("家庭账面资产或负债不完整");
        if (cover==null) {
            if (report.accounts().stream().anyMatch(a->a.group().equals("INVESTMENT")))
                gaps.add("券商未接入，当前按家庭账面列示");
        } else if (snapshot==null) {
            gaps.add("等待已绑定账户的估值"); valid=false;
        } else {
            var asOf=Instant.parse(text(snapshot,"asOf"));
            var lastDay=asOf.atZone(ZoneId.of("Asia/Shanghai")).toLocalDate();
            if (!"verified".equals(text(snapshot,"status"))) {
                gaps.add("估值状态 "+text(snapshot,"status"));
                for (var g:snapshot.path("gaps")) gaps.add(g.asString("估值资料缺失"));
                valid=false;
            }
            Set<String> scope=new HashSet<>();
            for (Mapping m:mapping) {
                scope.add(m.asset());
                if (m.debt()!=null) scope.add(m.debt());
                if (m.transit()) { gaps.add(m.id()+" 在途划拨待核对"); valid=false; }
                if (!balance.containsKey(m.asset()) || m.debt()!=null && !balance.containsKey(m.debt())) valid=false;
                else {
                    covered=covered.add(balance.get(m.asset()));
                    if (m.debt()!=null) coveredDebt=coveredDebt.subtract(balance.get(m.debt()));
                }
            }
            if (ledger.events().stream().anyMatch(e->e.bookedOn().isAfter(lastDay))) {
                gaps.add("家庭入账晚于估值截止，等待新快照"); valid=false;
            }
            for (var a:report.accounts()) if (a.group().equals("INVESTMENT") && !scope.contains(a.id())) {
                gaps.add(a.name()+" 未纳入估值范围"); valid=false;
            }
            if (valid) {
                BigInteger markedAssets=new BigInteger(assets).subtract(covered);
                BigInteger markedDebt=new BigInteger(debt).subtract(coveredDebt);
                for (var a:snapshot.path("accounts")) {
                    markedAssets=markedAssets.add(whole(a,"assetsFen"));
                    markedDebt=markedDebt.add(whole(a,"debtFen"));
                }
                assets=markedAssets.toString(); debt=markedDebt.toString(); net=markedAssets.subtract(markedDebt).toString();
            }
        }
        var plan=latest(s,"plan");
        var timeline=new ArrayList<>(db.query("""
            select (payload->'point')::text from wealth.revision where domain='investment'
            and space_id=? order by seq desc limit 400
            """,(rs,n)->json.readValue(rs.getString(1),Point.class),s));
        Collections.reverse(timeline);
        if (timeline.isEmpty() || !timeline.getLast().version().equals(""+v)) {
            var investment=snapshot==null ? null : sum(snapshot,"netFen");
            if (overlay!=null || snapshot==null || timeline.isEmpty() || !Objects.equals(timeline.getLast().netFen(),net))
                timeline.add(new Point(""+v,snapshot==null?report.to().toString():text(snapshot,"asOf"),
                    valid?net:null,report.version(),manifest.get("investment"),investment,overlay==null?null:sum(overlay,"flowFen"),overlay==null?null:sum(overlay,"fxEffectFen"),
                    metric(report,"surplus"),report.from().toString(),
                    overlay==null?null:Attribution.component(overlay,"cn"),
                    overlay==null?null:Attribution.component(overlay,"hk"),
                    overlay==null?null:Attribution.component(overlay,"us")));
        }
        String month=YearMonth.from(report.from()).toString();
        var attribution=Attribution.monthly(month,metric(report,"surplus"),valid?net:null,timeline);
        return new View("wealthos.wealth.v1",""+v,ledger,snapshot,valid?assets:null,valid?debt:null,
            valid?net:null,valid?covered.subtract(coveredDebt).toString():null,mapping,gaps,manifest,
            plan==null?null:json.treeToValue(plan,Plan.class),
            db.queryForObject("select demo from wealth.space where id=?",Boolean.class,s),timeline,Attribution.split(snapshot,valid?assets:null),attribution);
    }

    static String add(String a,String b) { return new BigInteger(a).add(new BigInteger(b)).toString(); }
    static String sum(JsonNode facts,String key) {
        String sum="0";
        for (var a:facts.path("accounts")) {
            if (!a.hasNonNull(key) || !a.path(key).asString("").matches("0|-?[1-9][0-9]{0,26}")) return null;
            sum=add(sum,text(a,key));
        }
        return sum;
    }
}
