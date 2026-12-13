"""Financial core HTTP, isolation, attribution and concurrency acceptance."""
import json
from concurrent.futures import ThreadPoolExecutor
from threading import Barrier
from dev import ROOT, http
from synthetic import api


def verify_report(db, identity, fixture, ids):
    base=db.base
    report=api(base,identity,"report")
    assert (report["from"],report["to"]) == ("2026-01-01","2026-01-31")
    expected={**fixture["expected_metrics_fen"],"credit_consumption":80000}
    actual={m["metric"]:int(m["amountFen"]) for m in report["metrics"]}
    assert actual == expected, actual
    balances={a["id"]:int(a["signedFen"]) for a in report["accounts"]}
    assert balances == fixture["expected_balances_fen"],balances
    query={k:report[k] for k in ("from","to","version")}
    for metric,value in expected.items():
        result=api(base,identity,"evidence",query={**query,"metric":metric})
        assert not result["hasMore"]
        assert sum(int(item["amountFen"]) for item in result["items"]) == value
        if metric=="credit_consumption":
            assert {row["eventId"] for row in result["items"]} == {ids["card-purchase"],ids["card-refund"]}
        if metric=="consumption":
            assert ids["card-repayment"] not in {row["eventId"] for row in result["items"]}
    api(base,identity,"evidence",status=404,query={**query,"metric":"account","accountId":"absent"})
    for account,value in balances.items():
        rows=api(base,identity,"evidence",query={**query,"metric":"account","accountId":account})["items"]
        assert sum(int(r["amountFen"]) for r in rows)==value
    for event in fixture["events"]:
        result=api(base,identity,"events",query={"eventId":ids[event["id"]],"version":report["version"]})
        assert result["sourceRef"] == "synthetic/"+event["id"]
        assert [[row["accountId"],int(row["amountFen"])] for row in result["postings"]]==event["postings"]
    day=api(base,identity,"report",query={"from":"2026-01-04","to":"2026-01-04"})
    assert {m["metric"]:m["amountFen"] for m in day["metrics"]}["consumption"]=="-20000"
    assert {a["id"]:a["signedFen"] for a in day["accounts"]}["card"]=="-80000"
    api(base,identity,"report",status=400,query={"from":"2026-01-04"})
    print("PASS 12 API receipts / 25 exact postings / 10 balances / 9 golden metrics + credit attribution and all drill-downs")


def verify_writes(db, golden, ids):
    base=db.base
    owner=db.issue("写入验收")
    reader=(golden[0],golden[1],owner[2])
    accounts=[dict(id="cash",label="现金",group="LIQUID",openingOn="2026-01-01",openingFen="0"),
              dict(id="meal",label="餐饮",group="CONSUMPTION")]
    for account in accounts:
        api(base,owner,"accounts",account,201)
        api(base,owner,"accounts",account,200)
    api(base,owner,"accounts",{**accounts[0],"label":"另一科目"},409)
    entry=dict(sourceRef="synthetic/card-purchase",bookedOn="2026-02-01",label="餐费",kind="JOURNAL",
               postings=[dict(accountId="meal",amountFen="1250"),dict(accountId="cash",amountFen="-1250")])
    api(base,reader,"events",entry,404)
    db.sql(f"INSERT INTO wealth.membership(space_id,principal_id) VALUES ('{owner[2]}','{reader[1]}')")
    api(base,reader,"events",entry,403)
    api(base,reader,"accounts",{**accounts[0],"id":"other"},403)
    api(base,reader,"accounts")
    api(base,owner,"events",status=404,query={"eventId":ids["card-purchase"]})
    api(base,owner,"events",{**entry,"postings":[entry["postings"][0],dict(accountId="bank",amountFen="-1250")]},422)
    api(base,owner,"events",{**entry,"postings":[entry["postings"][0],dict(accountId="cash",amountFen="-1000")]},422)
    api(base,owner,"events",{**entry,"currency":"USD"},400)
    api(base,owner,"events",{**entry,"postings":[dict(accountId="meal",amountFen=1250),entry["postings"][1]]},400)
    before=api(base,owner,"report")
    barrier=Barrier(8)
    def retry(_):
        barrier.wait()
        code,_,body=http(base,f"/api/v1/spaces/{owner[2]}/events",owner[0],payload=entry)
        return code,json.loads(body)["id"]
    with ThreadPoolExecutor(max_workers=8) as pool:
        results=list(pool.map(retry,range(8)))
    assert sorted(code for code,_ in results)==[200]*7+[201],results
    assert len({event for _,event in results})==1
    first=results[0][1]
    api(base,owner,"events",{**entry,"label":"已变更"},409)
    stale={k:before[k] for k in ("from","to","version")}
    api(base,owner,"evidence",status=409,query={**stale,"metric":"consumption"})
    api(base,owner,"events",status=409,query={"eventId":first,"version":before["version"]})
    reverse=dict(sourceRef="undo/meal",bookedOn="2026-02-02",label="撤销餐费",originalId=first)
    api(base,reader,"reversals",reverse,403)
    api(base,owner,"reversals",{**reverse,"originalId":ids["card-purchase"]},404)
    api(base,owner,"reversals",{**reverse,"bookedOn":"2026-01-10"},422)
    undo=api(base,owner,"reversals",reverse,201)["id"]
    assert api(base,owner,"reversals",reverse)["id"]==undo
    api(base,owner,"reversals",{**reverse,"sourceRef":"duplicate"},409)
    api(base,owner,"reversals",{**reverse,"sourceRef":"nested","originalId":undo},409)
    old=api(base,owner,"events",query={"eventId":first})
    corrected=api(base,owner,"events",query={"eventId":undo})
    assert old["reversedBy"]==undo and corrected["reversesId"]==first
    assert [int(p["amountFen"]) for p in corrected["postings"]]==[-1250,1250]
    total=api(base,owner,"report")
    assert all(m["amountFen"]=="0" for m in total["metrics"]),total
    api(base,owner,"accounts",dict(id="unknown",label="未知存款",group="LIQUID"),201)
    api(base,owner,"accounts",dict(id="missing",label="缺少期初分录",group="INVESTMENT",
                                  openingOn="2026-01-01",openingFen="100"),201)
    gaps={m["metric"]:m for m in api(base,owner,"report")["metrics"]}
    assert gaps["net_worth"]["amountFen"] is None and set(gaps["net_worth"]["gaps"])=={"未知存款","缺少期初分录"}
    assert gaps["consumption"]["amountFen"]=="0"
    api(base,owner,"accounts",dict(id="card",label="信用卡",group="CREDIT_CARD"),201)
    api(base,owner,"events",{**entry,"sourceRef":"mixed","postings":[
        dict(accountId="meal",amountFen="100"),dict(accountId="card",amountFen="-80"),dict(accountId="cash",amountFen="-20")]},201)
    mixed={m["metric"]:m["amountFen"] for m in api(base,owner,"report")["metrics"]}
    assert mixed["credit_consumption"] is None and mixed["consumption"]=="100"
    extreme={**entry,"sourceRef":"large-amount","postings":[
        dict(accountId="cash",amountFen="-9223372036854775808"),dict(accountId="meal",amountFen="9223372036854775807"),
        dict(accountId="meal",amountFen="1")]}
    maximum=api(base,owner,"events",extreme,201)["id"]
    amount=api(base,owner,"report")["metrics"]
    assert next(m for m in amount if m["metric"]=="consumption")["amountFen"]=="9223372036854775908"
    api(base,owner,"reversals",{**reverse,"originalId":maximum,"sourceRef":"undo/large-amount"},201)
    amount=api(base,owner,"report")["metrics"]
    assert next(m for m in amount if m["metric"]=="consumption")["amountFen"]=="100"
    print("PASS concurrent replay 1 create + 7 replays, source conflicts, write authorization, exact reversal, stale report and missing opening")


def verify_upgrade(db):
    """Commit legacy rows and upgrade through the current schema as the migration owner."""
    database="wealth_upgrade_check"
    db.sql("CREATE DATABASE wealth_upgrade_check OWNER wealth_owner",role="bootstrap",db="postgres")
    migrations=ROOT/"backend/src/main/resources/db/migration"
    for name in ("V1__spaces_and_ledger.sql","V2__bind_memberships_to_valid_credentials.sql"):
        db.sql((migrations/name).read_text(),db=database)
    sid="00000000-0000-4000-8000-000000000001"
    actor="00000000-0000-4000-8000-000000000002"
    db.sql(f"""BEGIN;
        INSERT INTO wealth.principal VALUES ('{actor}');
        INSERT INTO wealth.space VALUES ('{sid}','历史合成空间','PERSONAL');
        INSERT INTO wealth.membership VALUES ('{sid}','{actor}');
        INSERT INTO wealth.account VALUES ('{sid}','legacy-bank','ASSET'),('{sid}','legacy-income','INCOME');
        INSERT INTO wealth.event(space_id,id,source_ref,booked_on) VALUES ('{sid}','old-id','old-source','2025-12-31');
        INSERT INTO wealth.posting VALUES ('{sid}','old-id',1,'legacy-bank',123),('{sid}','old-id',2,'legacy-income',-123);
        COMMIT;""",db=database)
    db.sql((migrations/"V3__financial_core.sql").read_text(),db=database)
    db.sql((migrations/"V4__statement_import.sql").read_text(),db=database)
    from finance_acceptance import verify_v4_backfill
    verify_v4_backfill(db,database,migrations/"V5__financial_revisions.sql")
    for new in ("V5__financial_revisions.sql","V6__wealth.sql"):
        db.sql((migrations/new).read_text(),db=database)
    assert db.sql("SELECT count(*) FROM wealth.statement_import",db=database)=="0"
    rows=db.sql("""SELECT can_post FROM wealth.membership;
        SELECT kind,source_ref FROM wealth.event;
        SELECT report_group,opening_on IS NULL FROM wealth.account WHERE id='legacy-bank';
        SELECT amount_fen FROM wealth.posting ORDER BY line_no;""",db=database).splitlines()
    assert rows==["f","LEGACY\told-source","UNCLASSIFIED\tt","123","-123"],rows
    print("PASS existing M0 database upgrade preserves committed balances, source references and read-only memberships")
