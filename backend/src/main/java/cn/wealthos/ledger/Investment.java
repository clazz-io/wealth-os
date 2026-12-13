package cn.wealthos.ledger;

import java.math.*;
import java.security.*;
import java.security.spec.X509EncodedKeySpec;
import java.time.*;
import java.util.*;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.core.StreamReadFeature;
import tools.jackson.databind.*;
import tools.jackson.databind.json.JsonMapper;

/** The family service verifies signed facts and conversions. It never owns trades. */
final class Investment {
    record Mapping(String id, String asset, String debt, boolean transit) {}
    record Coverage(String producer, String scope, String publicKey, List<Mapping> accounts) {}
    record Envelope(String payload, String signature) {}
    private static final ObjectMapper STRICT = JsonMapper.builder()
        .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
        .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS).build();

    static ResponseStatusException invalid() { return new ResponseStatusException(HttpStatus.UNPROCESSABLE_CONTENT); }
    static void check(boolean ok) { if (!ok) throw invalid(); }
    static String text(JsonNode obj,String name) {
        var n=obj.path(name);
        check(n.isString() && !n.asString().isBlank() && n.asString().length()<=512);
        return n.asString();
    }
    static boolean amount(String s) { return s!=null && s.matches("0|[1-9][0-9]{0,26}"); }
    static BigInteger whole(JsonNode obj,String name) {
        String s=text(obj,name);
        check(amount(s));
        return new BigInteger(s);
    }
    static BigDecimal decimal(JsonNode obj,String field) {
        String s=text(obj,field);
        check(s.matches("(0|[1-9][0-9]{0,17})(\\.[0-9]{1,12})?"));
        var n=new BigDecimal(s);
        check(n.signum()>0 && n.precision()-n.scale()<=14);
        if (!field.equals("rate")) check(n.scale()<=8);
        return n;
    }
    // Match the producer's canonical identity even for an incomplete statement.
    // An unknown valuation may be shown as a gap. A conflicting identity is unsafe to display.
    private record Listing(String issuer,String shareClass,String currency) {}
    private static String currency(JsonNode item) {
        String c=text(item,"currency");
        check(Set.of("CNY","HKD","USD").contains(c));
        return c;
    }
    private static String listing(JsonNode p,Map<String,Listing> listings) {
        String id=text(p,"securityId"), venue=text(p,"exchange"), symbol=text(p,"symbol");
        String share=text(p,"shareClass");
        check(id.equals(venue+":"+symbol));
        boolean valid=switch(venue) {
            case "SSE","SZSE","BSE" -> {
                boolean market=switch(venue) {
                    case "SSE" -> symbol.matches("[569][0-9]{5}") && !symbol.startsWith("920");
                    case "SZSE" -> symbol.matches("[0123][0-9]{5}");
                    default -> symbol.matches("[48][0-9]{5}|920[0-9]{3}");
                };
                yield market && Set.of("A","ETF").contains(share);
            }
            case "HKEX" -> symbol.matches("[0-9]{5}") && Set.of("ORDINARY","ETF","H").contains(share);
            case "NYSE","NASDAQ","NYSEARCA" -> symbol.matches("[A-Z]{1,8}(?:[.-][A-Z])?")
                && Set.of("ORDINARY","ETF","ADR").contains(share);
            default -> false;
        };
        check(valid);
        var info=new Listing(text(p,"issuerId"),share,currency(p));
        var prior=listings.putIfAbsent(id,info);
        check(prior==null || prior.equals(info));
        if (p.hasNonNull("costMinor")) whole(p,"costMinor");
        if (p.hasNonNull("adrRatio")) {
            check(share.equals("ADR"));
            decimal(p,"adrRatio");
        }
        return id;
    }

    static PublicKey key(String raw) {
        try {
            byte[] bytes=Base64.getDecoder().decode(raw);
            check(bytes.length==32);
            return KeyFactory.getInstance("Ed25519").generatePublic(new X509EncodedKeySpec(
                HexFormat.of().parseHex("302a300506032b6570032100"+HexFormat.of().formatHex(bytes))));
        } catch (Exception e) { throw invalid(); }
    }
    static JsonNode verify(Envelope signed,Coverage coverage) {
        check(coverage!=null && signed.payload()!=null && signed.signature()!=null);
        if (signed.payload().length()>5_500_000) throw new ResponseStatusException(HttpStatus.CONTENT_TOO_LARGE);
        try {
            byte[] payload=Base64.getDecoder().decode(signed.payload());
            var verifier=Signature.getInstance("Ed25519");
            verifier.initVerify(key(coverage.publicKey()));
            verifier.update(payload);
            check(verifier.verify(Base64.getDecoder().decode(signed.signature())));
            var doc=STRICT.readTree(payload);
            check("wealthos.investment.v2".equals(text(doc,"contract")));
            check(coverage.scope().equals(text(doc,"scope")) && coverage.producer().equals(text(doc,"producer")));
            text(doc,"snapshotId"); text(doc,"researchVersion"); text(doc,"evidence");
            check(whole(doc,"revision").longValueExact()>0);
            Instant at=Instant.parse(text(doc,"asOf"));
            Instant known=Instant.parse(text(doc,"knownAt"));
            check(!at.isAfter(known) && !known.isAfter(Instant.now().plusSeconds(300)));
            var statement=LocalDate.parse(text(doc,"statementDate"));
            var reportDay=at.atZone(ZoneId.of("Asia/Shanghai")).toLocalDate();
            check(!statement.isAfter(reportDay));
            if (doc.has("reportingCurrency")) check(text(doc,"reportingCurrency").equals("CNY"));
            String status=text(doc,"status");
            check(Set.of("verified","partial","stale","nav_only").contains(status));
            boolean complete=status.equals("verified");
            check(doc.path("gaps").isArray() && (!complete || doc.path("gaps").isEmpty()));
            if (complete) check(!statement.isBefore(reportDay.minusDays(7)));
            var listings=new HashMap<String,Listing>();
            var rates=new HashMap<String,BigDecimal>();
            rates.put("CNY",BigDecimal.ONE);
            String fxVersion=text(doc,"fxVersion");
            check(doc.path("fx").isArray());
            for (var fx:doc.path("fx")) {
                String source=text(fx,"from");
                check(Set.of("HKD","USD").contains(source) && text(fx,"to").equals("CNY"));
                var fxAt=Instant.parse(text(fx,"at"));
                check(!fxAt.isAfter(at) && text(fx,"version").equals(fxVersion));
                if (complete) check(!fxAt.isBefore(at.minus(Duration.ofDays(7))));
                text(fx,"source");
                check(rates.put(source,decimal(fx,"rate"))==null);
            }
            var expected=new HashSet<String>();
            for (var mapping:coverage.accounts()) expected.add(mapping.id());
            check(doc.path("accounts").isArray());
            for (var a:doc.path("accounts")) {
                check(expected.remove(text(a,"id")));
                text(a,"name");
                check(a.path("cash").isArray() && a.path("positions").isArray() && a.path("gaps").isArray());
                if (complete) check(a.path("gaps").isEmpty() && !a.path("cash").isEmpty());
                var assets=BigInteger.ZERO;
                var debt=BigInteger.ZERO;
                var currencies=new HashSet<String>();
                for (var c:a.path("cash")) {
                    check(currencies.add(currency(c)));
                    if (complete || c.hasNonNull("cashFen")) assets=assets.add(convert(c,"cash",rates));
                    else whole(c,"cashMinor");
                    if (complete || c.hasNonNull("debtFen")) debt=debt.add(convert(c,"debt",rates));
                    else whole(c,"debtMinor");
                }
                var securities=new HashSet<String>();
                for (var p:a.path("positions")) {
                    check(securities.add(listing(p,listings)));
                    var quantity=decimal(p,"quantity");
                    if (p.hasNonNull("valuedAt")) check(!Instant.parse(text(p,"valuedAt")).isAfter(at));
                    if (p.hasNonNull("price")) decimal(p,"price");
                    if (!complete && !p.hasNonNull("marketMinor")) {
                        check(!p.hasNonNull("marketFen"));
                        continue;
                    }
                    check(p.hasNonNull("valuedAt"));
                    check(quantity.multiply(decimal(p,"price")).movePointRight(2)
                        .setScale(0,RoundingMode.HALF_EVEN).toBigIntegerExact().equals(whole(p,"marketMinor")));
                    if (complete || p.hasNonNull("marketFen")) assets=assets.add(convert(p,"market",rates));
                }
                if (!complete) continue;
                check(assets.equals(whole(a,"assetsFen")) && debt.equals(whole(a,"debtFen")));
                check(assets.subtract(debt).toString().equals(text(a,"netFen")));
                for (String field:List.of("flowFen","fxEffectFen"))
                    if (a.hasNonNull(field)) check(text(a,field).matches("0|-?[1-9][0-9]{0,26}"));
            }
            check(expected.isEmpty() || !complete);
            return doc;
        } catch (Exception error) { throw invalid(); }
    }

    private static BigInteger convert(JsonNode item,String field,Map<String,BigDecimal> rates) {
        BigDecimal rate=rates.get(text(item,"currency"));
        check(rate!=null);
        BigInteger n=new BigDecimal(whole(item,field+"Minor")).multiply(rate)
            .setScale(0,RoundingMode.HALF_EVEN).toBigIntegerExact();
        check(n.equals(whole(item,field+"Fen")));
        return n;
    }
}
