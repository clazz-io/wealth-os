package cn.wealthos.ledger;

import static cn.wealthos.identity.BearerAuthentication.CREDENTIAL_DIGEST;
import cn.wealthos.space.SpaceAccess;
import java.time.LocalDate;
import java.time.YearMonth;
import java.time.ZoneId;
import java.util.*;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

@RestController
@RequestMapping("/api/v1/spaces/{space}")
@Transactional(readOnly=true,isolation=Isolation.REPEATABLE_READ)
class Reports {
    private static final List<String> METRICS = List.of("net_worth","liquid_assets","consumption","credit_consumption","income",
        "financial_fees","liquid_change_excluding_opening","investment_assets","liabilities","surplus");
    record Balance(String id, String name, String accountClass, String group, String signedFen, boolean openingKnown) {}
    record Total(String metric, String amountFen, List<String> gaps) {}
    record Report(LocalDate from, LocalDate to, String version, List<Total> metrics, List<Balance> accounts) {}
    record Contribution(String eventId, LocalDate bookedOn, String label, String amountFen) {}
    record Evidence(List<Contribution> items, boolean hasMore) {}
    private final JdbcTemplate jdbc;
    private final SpaceAccess access;

    Reports(JdbcTemplate jdbc, SpaceAccess access) { this.jdbc=jdbc; this.access=access; }

    @GetMapping("/report")
    public Report report(@PathVariable UUID space, @RequestAttribute(CREDENTIAL_DIGEST) String digest,
                         @RequestParam(required=false) LocalDate from, @RequestParam(required=false) LocalDate to) {
        long version = access.version(space,digest);
        if (from == null && to == null) {
            LocalDate last = jdbc.queryForObject("select max(booked_on) from wealth.event where space_id=?",LocalDate.class,space);
            YearMonth month = YearMonth.from(last == null ? LocalDate.now(ZoneId.of("Asia/Shanghai")) : last);
            from=month.atDay(1); to=month.atEndOfMonth();
        }
        validatePeriod(from,to);
        List<Balance> accounts = jdbc.query("""
            select a.id,coalesce(a.label,a.id),a.class,a.report_group,coalesce(sum(l.fen),0) as balance,
                a.class not in ('ASSET','LIABILITY') or (a.opening_on <= ? and
                a.opening_fen=coalesce(sum(l.fen) filter (where l.economic_kind='OPENING'),0)
                and count(*) filter (where l.booked_on < a.opening_on and l.economic_kind <> 'OPENING')=0) as known
            from wealth.account a left join wealth.ledger_line l on l.space_id=a.space_id
                and l.account_id=a.id and l.booked_on<=?
            where a.space_id=? group by a.space_id,a.id order by a.id
            """,(rs,n) -> new Balance(rs.getString(1),rs.getString(2),rs.getString(3),rs.getString(4),
                rs.getBoolean(6) ? rs.getString(5) : null,rs.getBoolean(6)),to,to,space);
        Map<String,String> totals=new HashMap<>();
        jdbc.query("""
            select metric,sum(delta) from wealth.metric_line
            where space_id=? and booked_on<=? and (not period or booked_on>=?) group by metric
            """,rs -> { totals.put(rs.getString(1),rs.getString(2)); },space,to,from);
        boolean legacyCash = Boolean.TRUE.equals(jdbc.queryForObject("""
            select exists(select 1 from wealth.ledger_line where space_id=? and booked_on between ? and ?
                   and report_group='LIQUID' and economic_kind='LEGACY')
            """,Boolean.class,space,from,to));
        boolean mixedCard = Boolean.TRUE.equals(jdbc.queryForObject("""
            select exists(select 1 from wealth.card_payment c join wealth.event e
                on (e.space_id,e.id)=(c.space_id,c.event_id) where c.space_id=? and c.mixed and e.booked_on between ? and ?)
            """,Boolean.class,space,from,to));
        List<Total> metrics = new ArrayList<>();
        for (String metric : METRICS) {
            List<String> missing=new ArrayList<>();
            for (Balance account : accounts) {
                if (missingFor(metric,account)) missing.add(account.name());
            }
            if (accounts.isEmpty()) missing.add("尚未建立账户");
            if (legacyCash && metric.equals("liquid_change_excluding_opening")) missing.add("历史凭证期初性质未知");
            if (mixedCard && metric.equals("credit_consumption")) missing.add("混合支付的消费归属待确认");
            metrics.add(new Total(metric,missing.isEmpty() ? totals.getOrDefault(metric,"0") : null,missing));
        }
        return new Report(from,to,Long.toString(version),metrics,accounts);
    }

    private static boolean missingFor(String metric, Balance a) {
        boolean unknownAsset = a.group().equals("UNCLASSIFIED") && a.accountClass().equals("ASSET");
        return switch (metric) {
            case "net_worth" -> !a.openingKnown();
            case "liabilities" -> a.accountClass().equals("LIABILITY") && !a.openingKnown();
            case "liquid_assets" -> unknownAsset || (a.group().equals("LIQUID") && !a.openingKnown());
            case "investment_assets" -> unknownAsset || (a.group().equals("INVESTMENT") && !a.openingKnown());
            case "liquid_change_excluding_opening" -> unknownAsset;
            case "credit_consumption" -> a.group().equals("UNCLASSIFIED") && Set.of("LIABILITY","EXPENSE").contains(a.accountClass());
            case "consumption","financial_fees" -> a.group().equals("UNCLASSIFIED") && a.accountClass().equals("EXPENSE");
            default -> false;
        };
    }

    @GetMapping("/evidence")
    public Evidence evidence(@PathVariable UUID space, @RequestAttribute(CREDENTIAL_DIGEST) String digest,
                             @RequestParam LocalDate from, @RequestParam LocalDate to, @RequestParam long version,
                             @RequestParam String metric, @RequestParam(required=false) String accountId,
                             @RequestParam(defaultValue="0") int offset) {
        access.checkVersion(access.version(space,digest),version);
        validatePeriod(from,to);
        if (offset < 0) throw new ResponseStatusException(HttpStatus.BAD_REQUEST);
        String source;
        Object[] args;
        if (metric.equals("account") && accountId != null) {
            if (!Boolean.TRUE.equals(jdbc.queryForObject(
                    "select exists(select 1 from wealth.account where space_id=? and id=?)",
                    Boolean.class,space,accountId))) throw new ResponseStatusException(HttpStatus.NOT_FOUND);
            source = "select event_id,booked_on,label,fen as delta from wealth.ledger_line where space_id=? and account_id=? and booked_on<=?";
            args = new Object[]{space,accountId,to,offset};
        } else if (METRICS.contains(metric) && accountId == null) {
            source = "select event_id,booked_on,label,delta from wealth.metric_line where space_id=? and metric=? and booked_on<=? and (not period or booked_on>=?)";
            args = new Object[]{space,metric,to,from,offset};
        } else throw new ResponseStatusException(HttpStatus.BAD_REQUEST);
        List<Contribution> rows=jdbc.query("select event_id,booked_on,label,sum(delta) from (" + source + """
            ) contributions group by event_id,booked_on,label having sum(delta)<>0
            order by booked_on desc,event_id limit 51 offset ?
            """,(rs,n) -> new Contribution(rs.getString(1),rs.getObject(2,LocalDate.class),rs.getString(3),rs.getString(4)),args);
        return new Evidence(rows.subList(0,Math.min(rows.size(),50)),rows.size()>50);
    }

    record Row(String eventId, LocalDate bookedOn, String label, String amountFen, String kind) {}
    record Category(String accountId, String amountFen) {}
    record Page(List<Row> items,List<Category> categories,boolean hasMore) {}

    @GetMapping("/journal")
    public Page journal(@PathVariable UUID space,@RequestAttribute(CREDENTIAL_DIGEST) String digest,
                        @RequestParam LocalDate from,@RequestParam LocalDate to,@RequestParam long version,
                        @RequestParam(required=false) String category,
                        @RequestParam(defaultValue="0") int offset) {
        access.checkVersion(access.version(space,digest),version);
        validatePeriod(from,to);
        if (offset<0) throw new ResponseStatusException(HttpStatus.BAD_REQUEST);
        List<Row> events=jdbc.query("""
            select event_id,booked_on,label,sum(fen) filter (where fen>0),kind
            from wealth.ledger_line l where space_id=? and booked_on between ? and ?
              and (?::text is null or exists(select 1 from wealth.posting p where p.space_id=l.space_id
                  and p.event_id=l.event_id and p.account_id=?))
            group by event_id,booked_on,label,kind order by booked_on desc,event_id limit 51 offset ?
            """,(rs,n)->new Row(rs.getString(1),rs.getObject(2,LocalDate.class),rs.getString(3),
                    rs.getString(4),rs.getString(5)),space,from,to,category,category,offset);
        List<Category> categories=jdbc.query("""
            select account_id,sum(fen) from wealth.ledger_line where space_id=? and booked_on between ? and ?
            and report_group='CONSUMPTION' group by account_id order by sum(fen) desc,account_id
            """,(rs,n)->new Category(rs.getString(1),rs.getString(2)),space,from,to);
        return new Page(events.subList(0,Math.min(events.size(),50)),categories,events.size()>50);
    }

    private static void validatePeriod(LocalDate from, LocalDate to) {
        if (from == null || to == null || to.isBefore(from)) throw new ResponseStatusException(HttpStatus.BAD_REQUEST);
    }
}
