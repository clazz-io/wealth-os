package cn.wealthos.ledger;

import java.math.BigInteger;
import java.time.*;
import java.util.*;
import tools.jackson.databind.JsonNode;

/** Report month uses the Shanghai household day, not a local exchange's trade date. */
record Attribution(String month,String changeFen,String surplusFen,String profitFen,
                   String cnFen,String hkFen,String usFen,String fxFen,String otherFen) {
    record Allocation(String cn,String hk,String us,String other) {}
    static Allocation split(JsonNode investment,String assets) {
        if (assets==null) return new Allocation(null,null,null,null);
        var cn=BigInteger.ZERO; var hk=BigInteger.ZERO; var us=BigInteger.ZERO;
        if (investment!=null) for (var account:investment.path("accounts")) for (var p:account.path("positions")) {
            BigInteger n=Investment.whole(p,"marketFen");
            switch(Investment.text(p,"exchange")) {
                case "SSE","SZSE","BSE" -> cn=cn.add(n);
                case "HKEX" -> hk=hk.add(n);
                default -> us=us.add(n);
            }
        }
        BigInteger other=new BigInteger(assets).subtract(cn).subtract(hk).subtract(us);
        if (other.signum()<0) return new Allocation(null,null,null,null);
        return new Allocation(cn.toString(),hk.toString(),us.toString(),other.toString());
    }
    static String component(JsonNode facts,String market) {
        BigInteger total=BigInteger.ZERO;
        for (var account:facts.path("accounts")) {
            var value=account.path("marketPnlFen").path(market);
            if (value.isMissingNode() || value.isNull()) return null;
            Investment.check(value.isString() && value.asString().matches("0|-?[1-9][0-9]{0,26}"));
            total=total.add(new BigInteger(value.asString()));
        }
        return total.toString();
    }

    static LocalDate day(String at) {
        return Instant.parse(at).atZone(ZoneId.of("Asia/Shanghai")).toLocalDate();
    }

    static Attribution monthly(String month,String surplus,String net,List<Portfolio.Point> h) {
        var partial=new Attribution(month,null,surplus,null,null,null,null,null,null);
        if (net==null || h.size()<2) return partial;
        var opening=YearMonth.parse(month).atDay(1).minusDays(1);
        int first=h.size()-1;
        while (first>=0 && !h.get(first).investment().isEmpty() && day(h.get(first).asOf()).isAfter(opening)) first--;
        if (first<0 || first==h.size()-1) return partial;
        var start=h.get(first);
        if (start.netFen()==null || start.investment().isEmpty() || !day(start.asOf()).equals(opening))
            return partial;
        BigInteger change=new BigInteger(net).subtract(new BigInteger(start.netFen()));
        var noFlow=new Attribution(month,change.toString(),surplus,null,null,null,null,null,null);
        BigInteger profit=BigInteger.ZERO,fx=BigInteger.ZERO,cn=BigInteger.ZERO,hk=BigInteger.ZERO,us=BigInteger.ZERO;
        boolean complete=true;
        for (int i=first+1;i<h.size();i++) {
            var a=h.get(i-1); var b=h.get(i);
            if (a.investmentFen()==null || b.investmentFen()==null || b.flowFen()==null || b.fxEffectFen()==null ||
                b.netFen()==null || !new BigInteger(b.investment()).subtract(new BigInteger(a.investment())).equals(BigInteger.ONE))
                return noFlow;
            var delta=new BigInteger(b.investmentFen()).subtract(new BigInteger(a.investmentFen()))
                .subtract(new BigInteger(b.flowFen())).subtract(new BigInteger(b.fxEffectFen()));
            profit=profit.add(delta);fx=fx.add(new BigInteger(b.fxEffectFen()));
            if (b.cnFen()==null || b.hkFen()==null || b.usFen()==null) complete=false;
            else {
                var x=new BigInteger(b.cnFen());var y=new BigInteger(b.hkFen());var z=new BigInteger(b.usFen());
                if (!x.add(y).add(z).equals(delta)) complete=false;
                cn=cn.add(x);hk=hk.add(y);us=us.add(z);
            }
        }
        // Never turn an unexplained residual into a confirmed adjustment.
        String rest=surplus==null?null:change.subtract(new BigInteger(surplus)).subtract(profit).subtract(fx).toString();
        return new Attribution(month,change.toString(),surplus,profit.toString(),complete?cn.toString():null,
            complete?hk.toString():null,complete?us.toString():null,fx.toString(),rest);
    }
}
