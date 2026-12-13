package cn.wealthos.ledger;

import static cn.wealthos.identity.BearerAuthentication.CREDENTIAL_DIGEST;
import static cn.wealthos.ledger.Investment.*;
import java.math.*;
import java.time.*;
import java.util.*;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

/** Four bounded read tools over one already-authorized repeatable-read value object. */
@RestController
@RequestMapping("/api/v1/spaces/{space}/insights")
class Insights {
    private final Portfolio portfolio;
    private final ModelGateway gateway;
    Insights(Portfolio portfolio,ModelGateway gateway) { this.portfolio=portfolio; this.gateway=gateway; }
    record Result(String version,String asOf,String topic,boolean configured,String model,String answer,
                  List<String> evidence,List<String> gaps,String state,Map<String,String> manifest) {}

    @GetMapping Result explain(@PathVariable UUID space,@RequestAttribute(CREDENTIAL_DIGEST) String digest,
                               @RequestParam String topic) {
        return execute(space,digest,topic,false);
    }
    @PostMapping Result summarize(@PathVariable UUID space,@RequestAttribute(CREDENTIAL_DIGEST) String digest,
                                  @RequestParam String topic) {
        return execute(space,digest,topic,true);
    }
    private Result execute(UUID space,String digest,String topic,boolean model) {
        var v=portfolio.read(space,digest,null);
        var lines=new ArrayList<String>();
        var refs=new LinkedHashSet<String>();
        var gaps=new ArrayList<>(v.gaps());
        var report=v.ledger().report();
        var day=v.ledger().events().stream().map(SnapshotReader.Entry::bookedOn).max(LocalDate::compareTo).orElse(report.to());
        String date=day.toString();
        refs.add("账本 v"+report.version()+" · "+report.from()+" 至 "+day);
        if (v.investment()!=null) {
            date=text(v.investment(),"asOf");
            refs.add("快照 "+v.manifest().get("snapshot")+" r"+v.manifest().get("investment")+" · 汇率 "+v.manifest().get("fx")+
                " · 研究 "+v.manifest().get("research")+" · "+date);
        }
        switch (topic) {
            case "spending","cash" -> {
                Map<String,Reports.Balance> accounts=new HashMap<>();
                for (var a:report.accounts()) accounts.put(a.id(),a);
                boolean spending=topic.equals("spending");
                var groups=new TreeMap<String,BigInteger>();
                var previous=report.from().minusMonths(1);
                var end=previous.plusDays(Math.min(day.getDayOfMonth(),previous.lengthOfMonth())-1);
                BigInteger compare=BigInteger.ZERO,current=BigInteger.ZERO;
                boolean prior=false;
                for (var e:v.ledger().events()) {
                    if (e.bookedOn().isBefore(previous)) continue;
                    boolean now=!e.bookedOn().isBefore(report.from());
                    if (!now && e.bookedOn().isAfter(end)) continue;
                    Set<String> types=new HashSet<>();
                    for (var p:e.postings()) {
                        var a=accounts.get(p.accountId());
                        types.add(a.group());
                        if (!a.group().equals("CONSUMPTION") || !spending) continue;
                        BigInteger amount=new BigInteger(p.amountFen());
                        if (!now) { prior=true; compare=compare.add(amount); }
                        else {
                            groups.merge(a.name(),amount,BigInteger::add);
                            if (e.bookedOn().getDayOfMonth()<=end.getDayOfMonth()) current=current.add(amount);
                        }
                        if (refs.size()<24) refs.add(e.sourceRef()+" · "+e.bookedOn());
                    }
                    if (!spending && now) {
                        String cash=e.metrics().get("liquid_change_excluding_opening");
                        String expense=e.metrics().get("consumption");
                        if (cash!=null) {
                            String name=types.contains("INVESTMENT")?"银证净划拨":types.contains("CREDIT_CARD")?"信用卡结算":
                                types.contains("REVENUE")?"收入到账":types.contains("FINANCE_FEE")?"财务费用":
                                expense!=null?"现金消费与退款":"其他现金变动";
                            groups.merge(name,new BigInteger(cash),BigInteger::add);
                        }
                        if ((cash!=null || expense!=null) && refs.size()<24) refs.add(e.sourceRef()+" · "+e.bookedOn());
                    }
                }
                lines.add("本月净消费 "+money(v.metric("consumption"))+"，生活现金变动 "+money(v.metric("liquid_change_excluding_opening"))+"。");
                groups.entrySet().stream().sorted((a,b)->b.getValue().abs().compareTo(a.getValue().abs())).limit(12)
                    .forEach(a->lines.add(a.getKey()+" "+money(a.getValue().toString())+"。"));
                if (spending) {
                    if (prior) {
                        lines.add("按已有凭证，两月前 "+end.getDayOfMonth()+" 天消费相差 "+money(current.subtract(compare).toString())+"。");
                        gaps.add("尚未核实两期每个账户的账单完整性");
                    } else gaps.add("上月同期缺少可比消费记录");
                } else lines.add("银证划拨和还本影响可用现金，信用卡消费按入账日计入净消费。");
            }
            case "change" -> {
                lines.add("本期家庭结余 "+money(v.metric("surplus"))+"，综合净资产 "+money(v.netFen())+"。");
                var m=v.attribution();
                if (m.changeFen()!=null) {
                    lines.add("本月净值变化 "+money(m.changeFen())+"，市场投资损益 "+money(m.profitFen())+"，汇率贡献 "+money(m.fxFen())+"。");
                    if (m.cnFen()!=null)
                        lines.add("A 股 "+money(m.cnFen())+"，港股 "+money(m.hkFen())+"，美股 "+money(m.usFen())+"。");
                    if (m.otherFen()!=null && !m.otherFen().equals("0")) gaps.add("尚待核实的月度差额 "+money(m.otherFen()));
                    if (m.profitFen()==null) gaps.add("月度资金流或汇率证据不足");
                }
                var h=v.history();
                if (h.size()<2) gaps.add("缺少两期可比估值");
                else {
                    var a=h.get(h.size()-2); var b=h.getLast();
                    refs.add("财富 v"+a.version()+" → v"+b.version());
                    if (a.netFen()==null || b.netFen()==null || a.investmentFen()==null || b.investmentFen()==null)
                        gaps.add("估值覆盖不完整");
                    else {
                        BigInteger change=diff(b.netFen(),a.netFen());
                        lines.add("两次估值间净资产变化 "+money(change.toString())+"。");
                        if (b.flowFen()==null || !a.investment().matches("[0-9]+") || !b.investment().matches("[0-9]+") ||
                                !diff(b.investment(),a.investment()).equals(BigInteger.ONE))
                            gaps.add("缺相邻快照或外部资金流，不能把净值差当收益");
                        else {
                            BigInteger gain=diff(b.investmentFen(),a.investmentFen()).subtract(new BigInteger(b.flowFen()));
                            lines.add("券商净流入 "+money(b.flowFen())+"，扣除资金流后的投资变动 "+money(gain.toString())+"。");
                            if (b.fxEffectFen()==null) gaps.add("缺汇率归因证据，投资变动含汇兑影响");
                            else lines.add("其中汇率贡献 "+money(b.fxEffectFen())+"，剔除汇率后的损益 "+
                                money(gain.subtract(new BigInteger(b.fxEffectFen())).toString())+"。");
                            if (a.month().equals(b.month()) && a.surplusFen()!=null && b.surplusFen()!=null) {
                                var family=diff(b.surplusFen(),a.surplusFen());
                                lines.add("区间新增家庭结余 "+money(family.toString())+"。");
                                var rest=change.subtract(gain).subtract(family);
                                if (rest.signum()!=0) gaps.add("尚待核对的调整 "+money(rest.toString()));
                            } else gaps.add("跨期结余需另行对齐");
                        }
                    }
                }
            }
            case "review" -> {
                if (v.investment()!=null) for (var a:v.investment().path("accounts"))
                    for (var p:a.path("positions")) {
                        if (lines.size()>=30) { if (!gaps.contains("只列前 30 项")) gaps.add("只列前 30 项"); break; }
                        String id=p.path("securityId").asString("未核实身份");
                        refs.add(id+" · "+p.path("evidence").asString("缺证据"));
                        lines.add(id+" · "+p.path("review").asString("判断待补")+" · "+p.path("valuation").asString("估值未覆盖")+"。");
                    }
                if (lines.isEmpty()) gaps.add("没有可核对的持仓研究");
            }
            default -> throw new ResponseStatusException(HttpStatus.BAD_REQUEST);
        }
        String state=gateway.configured()?"ready":"unconfigured";
        if (model && gateway.configured() && !lines.isEmpty()) {
            try {
                int selected=gateway.focus(space,topic,lines);
                lines.addFirst("模型选出的复核重点 · "+lines.get(selected));
                state="completed";
            } catch (Exception ex) { state="unavailable"; gaps.add("模型不可用或已达额度，保留业务工具结果"); }
            if (portfolio.version(space,digest)!=Long.parseLong(v.version())) throw new ResponseStatusException(HttpStatus.CONFLICT);
        }
        return new Result(v.version(),date,topic,gateway.configured(),gateway.name(),String.join("\n",lines),
            List.copyOf(refs),gaps,state,v.manifest());
    }
    private static String money(String n) { return n==null?"待核实":"¥"+new BigDecimal(new BigInteger(n),2).toPlainString(); }
    private static BigInteger diff(String a,String b) { return new BigInteger(a).subtract(new BigInteger(b)); }
}
