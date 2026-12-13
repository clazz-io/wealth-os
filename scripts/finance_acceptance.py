"""Financial revisions and evidence binding over the live authenticated endpoints."""
from concurrent.futures import ThreadPoolExecutor
from uuid import uuid4

from statement_acceptance import stage
from synthetic import api, load_synthetic


def verify(instance, identity):
    base = instance.base
    owner = instance.issue("合成期初与多来源")
    reader = instance.issue_reader(owner[2])
    outsider = (identity[0], identity[1], owner[2])

    def call(path, payload=None, status=200, query=None):
        return api(base, owner, path, payload, status, query)

    def version():
        return call("report")["version"]

    def amount(metric):
        return next(m["amountFen"] for m in call("report")["metrics"] if m["metric"] == metric)

    def declaration(account, balance, day="2026-02-01"):
        return dict(commandId=str(uuid4()), accountId=account, openingOn=day,
                    openingFen=balance, reason="合成银行期初核对", version=version())

    for code, group in [("bank","LIQUID"),("wallet","LIQUID"),("food","CONSUMPTION")]:
        call("accounts", dict(id=code, label=code, group=group), 201)
    assert amount("net_worth") is None
    opening = declaration("bank","10100")
    api(base, outsider, "openings", opening, 404)
    api(base, reader, "openings", opening, 403)
    call("openings", {**opening, "openingFen":10100}, 400)
    with ThreadPoolExecutor(max_workers=4) as pool:
        replies = list(pool.map(lambda _: call("openings", opening),range(4)))
    assert sum(r["created"] for r in replies) == 1
    call("openings", {**opening, "openingFen":"500"}, 409)
    call("openings", {**opening, "commandId":str(uuid4())}, 409)
    call("openings", declaration("wallet","0"))
    assert amount("net_worth") == "10100"
    call("openings", declaration("bank","10000"))
    assert amount("net_worth") == "10000" and amount("liquid_change_excluding_opening") == "0"
    history = call("openings", query={"accountId":"bank"})
    assert len(history)==2 and history[0]["previousFen"]=="10100" and len(history[0]["eventIds"])==1
    instance.sql("DELETE FROM wealth.opening_revision",role="wealth_app",expect="42501")
    instance.sql("DELETE FROM wealth.opening_revision",expect="23514")
    assert instance.sql("SELECT count(*) FROM wealth.opening_revision",role="wealth_app")=="0"

    def batch(provider, ref, code, initial, final, row):
        csv = (f"wealthos-v1,{provider},{ref},{code},2026-02-01,2026-02-28,{initial},{final}\n"
               "external_id,booked_on,label,amount_fen,counter_account_id\n" + row)
        return "statements/" + stage(base, owner, csv)["id"]

    def resolve(links=None, replacements=None):
        return dict(links=links or {}, replacements=replacements or {}, reason="人工核对合成回单",
                    version=version(), accounts={})

    bank = batch("bank","first","bank",10000,9000,"b,2026-02-02,转入钱包,-1000,wallet")
    event = call(bank+"/confirm",{"accounts":{}})["receipts"][0]["eventId"]
    assert call(bank+"/reconciliation")["status"]=="MATCHED"
    call("openings", declaration("bank","4000","2026-02-03"), 422)
    wallet = batch("wallet","first","wallet",0,1000,"w,2026-02-02,银行转入,1000,bank")
    link = resolve({"w":event})
    api(base, reader, wallet+"/resolve", link, 403)
    api(base, outsider, wallet+"/resolve", link, 404)
    assert call(wallet+"/resolve",link)["receipts"]==[
        dict(eventId=event, externalId="w", counterAccountId="bank", created=False)]
    assert call(wallet+"/reconciliation")["status"]=="MATCHED"
    assert amount("net_worth")=="10000" and amount("liquid_change_excluding_opening")=="0"
    assert len(call("observations",query={"eventId":event}))==2
    api(base, outsider, "observations", status=404, query={"eventId":event})
    bad=batch("wallet","invalid","wallet",0,1000,"z,2026-02-02,同额独立流水,1000,bank")
    call(bad+"/resolve",resolve({"z":event}),409)
    assert call(bad)["receipts"] is None

    sale=batch("bank","sale","bank",10000,8600,"s,2026-02-03,合成餐费,-400,food")
    original=call(sale+"/confirm",{"accounts":{}})["receipts"][0]["eventId"]
    channel=batch("wechat","sale","bank",10000,8600,"c,2026-02-03,微信绑卡,-400,food")
    assert not call(channel+"/resolve",resolve({"c":original}))["receipts"][0]["created"]
    voucher=dict(accountId="bank",externalId="synthetic-receipt",bookedOn="2026-02-02",
                 amountFen="-400",label="绑卡合成回单",eventId=original)
    evidence=dict(version=version(),provider="alipay",reason="人工核对合成回单",rows=[voucher])
    api(base, reader, "observations", evidence, 403)
    call("observations", {**evidence,"rows":[voucher,{**voucher,"externalId":"two"}]},409)
    assert call("observations",evidence)==1 and call("observations",evidence)==0
    call("observations",{**evidence,"rows":[{**voucher,"amountFen":"-401"}]},409)
    assert len(call("observations",query={"eventId":original}))==3
    assert amount("consumption")=="400"
    journal=call("journal",query={"version":version(),"from":"2026-02-01","to":"2026-02-28","category":"food"})
    assert len(journal["items"])==1 and journal["categories"]==[{"accountId":"food","amountFen":"400"}]
    revised_row="b,2026-02-02,转入钱包,-1000,wallet\ns,2026-02-03,修订餐费,-500,food"
    revision=batch("bank","revision","bank",10000,8500,revised_row)
    call(revision+"/confirm", {"accounts":{}},409)
    call(revision+"/resolve",resolve(replacements={"s":event}),409)
    failed=batch("bank","rollback","bank",10000,8500,revised_row+"\nz,2026-02-04,无效,-200,missing")
    before=version()
    call(failed+"/resolve",resolve(replacements={"s":original}),422)
    assert version()==before and call("events",query={"eventId":original})["reversedBy"] is None
    correct=resolve(replacements={"s":original})
    with ThreadPoolExecutor(max_workers=4) as workers:
        replies=list(workers.map(lambda _:call(revision+"/resolve",correct),range(4)))
    assert all(r==replies[0] for r in replies)
    replacement=next(r["eventId"] for r in replies[0]["receipts"] if r["externalId"]=="s")
    assert replacement!=original and amount("consumption")=="500"
    assert call(revision+"/reconciliation")["status"]=="MATCHED"
    assert call(sale+"/reconciliation")["status"]=="DIFFERENCE"
    assert call("events",query={"eventId":original})["reversedBy"]
    assert call("observations",query={"eventId":replacement})[0]["priorEventId"]==original
    next_batch=batch("bank","overlap","bank",10000,8500,revised_row)
    assert all(not r["created"] for r in call(next_batch+"/confirm",{"accounts":{}})["receipts"])
    assert call(next_batch+"/reconciliation")["status"]=="MATCHED"

    # Also attach the corrected statement after separate, manual reversal and rebooking.
    call("reversals",dict(sourceRef="manual/reverse",bookedOn="2026-02-03",
                          label="修订冲销",originalId=replacement),201)
    manual=call("events",dict(sourceRef="manual/rebook",bookedOn="2026-02-03",label="修订",
            kind="JOURNAL",postings=[dict(accountId="bank",amountFen="-550"),
                                    dict(accountId="food",amountFen="550")]),201)["id"]
    fix=batch("bank","rebook","bank",10000,8450,revised_row.replace("-500","-550"))
    call(fix+"/resolve",resolve({"s":manual},{"s":replacement}))
    assert amount("consumption")=="550" and call(fix+"/reconciliation")["status"]=="MATCHED"

    # A moved opening leaves cancelled opening entries on its old date. They are
    # not statement movements. Ordinary unmatched entries must still be reported.
    call("openings",declaration("bank","10000","2026-01-31"))
    adjusted=stage(base,owner,"wealthos-v1,bank,moved,bank,2026-01-31,2026-02-28,10000,8450\n"
                   "external_id,booked_on,label,amount_fen,counter_account_id\n"+revised_row.replace("-500","-550"))
    moved="statements/"+adjusted["id"]
    call(moved+"/confirm",{"accounts":{}})
    assert call(moved+"/reconciliation")["status"]=="MATCHED"

    # A joint M1 opening must not be reversed on the other account.
    joint=instance.issue("合成联合期初")
    load_synthetic(base,joint)
    old=api(base,joint,"report")["version"]
    api(base,joint,"openings",dict(commandId=str(uuid4()),accountId="bank",openingOn="2025-12-31",
                                  openingFen="900000",reason="核对",version=old))
    balances={r["id"]:r["signedFen"] for r in api(base,joint,"report")["accounts"]}
    assert balances["bank"]=="1264000" and balances["wallet"]=="122000"
    print("PASS missing/incorrect/joint opening, same-day reconciliation, multi-source evidence,"
          " revised imports, replacement links, rollback, RLS and concurrent replay")
    import os
    if os.getenv("WEALTH_LEGACY_PY"):
        verify_native(instance)
    else:
        print("SKIP optional personal-finance native parser. Set WEALTH_LEGACY_PY for cross-repository acceptance.")


def verify_native(instance):
    """Use the legacy parser solely for synthetic file conversion, then the Java API for all accounting."""
    import json
    import os
    from pathlib import Path
    import subprocess
    import tempfile

    env={**os.environ, "PYTHONDONTWRITEBYTECODE":"1",
         "PYTHONPATH":os.getenv("WEALTH_LEGACY_PATH","")}
    py=os.environ["WEALTH_LEGACY_PY"]
    source=Path(subprocess.check_output(
        [py,"-c","from wealth import exports;print(exports.__file__)"],
        env=env,text=True).strip()).parent/"examples/synthetic/native-august"
    convert=Path(__file__).with_name("convert_statement.py")
    subprocess.run([py,convert,"--self-test"],env=env,check=True)
    book=instance.issue("八月原生合成对账")
    base=instance.base

    def call(path, payload=None, status=200):
        return api(base, book, path, payload, status)

    def version():
        return call("report")["version"]

    for code, group in [("food","CONSUMPTION"),("salary","REVENUE")]:
        call("accounts",dict(id=code,label=code,group=group),201)

    checks=[("bank","bank.csv",200000,490000),("card","card.csv",-10000,-18610),
            ("wx","wechat.xlsx",50000,48150),("ali","alipay.csv",30000,28000)]
    for code,_,opening,_ in checks:
        call("accounts",dict(id=code,label=code,group="CREDIT_CARD" if code=="card" else "LIQUID"),201)
        call("openings",dict(commandId=str(uuid4()),accountId=code,openingOn="2026-07-31",
                             openingFen=str(opening),reason="合成建账",version=version()))
    ids={}
    paired={"SYN-W1":"SYN-C1","SYN-W2":"SYN-C2","SYN-W3":"SYN-C3","SYN-A1":"SYN-C4"}
    with tempfile.TemporaryDirectory() as tmp:
        for account,file,initial,final in checks:
            config=dict(provider="synthetic",accountId=account,month="2026-08",reference="august",
                        openingFen=str(initial),closingFen=str(final),bindings={"合成银行信用卡(1234)":"card"})
            out=Path(tmp)/account
            path=Path(tmp)/(account+".json")
            path.write_text(json.dumps(config),encoding="utf-8")
            subprocess.run([py,convert,"--config",path,"--input",source/file,"--out",out],
                           env=env,check=True)
            content=(out/"statement.csv").read_text("utf-8")
            batch=stage(base,book,content)
            path="statements/"+batch["id"]
            choices={"SYN-I":"salary","SYN-CR":"bank","SYN-BR":"card"}
            review={row["externalId"]:choices.get(row["externalId"],"food") for row in batch["rows"]}
            if account=="card":
                receipt=call(path+"/resolve",dict(accounts=review,links={"SYN-CR":ids["SYN-BR"]},
                            replacements={},reason="同笔还款，合成配对号一致",version=version()))
            else:
                receipt=call(path+"/confirm",dict(accounts=review))
            for row in receipt["receipts"]:
                ids[row["externalId"]]=row["eventId"]
            if (out/"channel.json").exists():
                evidence=json.loads((out/"channel.json").read_text("utf-8"))
                rows=[dict(row,eventId=ids[paired[row["externalId"]]]) for row in evidence["rows"]]
                command=dict(provider=evidence["provider"],reason="核对合成回单",rows=rows,version=version())
                assert call("observations",command)==len(rows)
                assert call("observations",command)==0
            assert call(path+"/reconciliation")["status"]=="MATCHED"
    assert ids["SYN-BR"]==ids["SYN-CR"] and ids["SYN-C2"]!=ids["SYN-C3"]
    metrics={m["metric"]:m["amountFen"] for m in call("report")["metrics"]}
    assert metrics["net_worth"]=="547540" and metrics["consumption"]=="22460"
    assert metrics["income"]=="300000" and metrics["credit_consumption"]=="18610"
    print("PASS external native parser → four reconciled accounts, bank/card repayment linked once,"
          " four channel receipts and independent same-amount purchases")
def verify_v4_backfill(instance,database,migration):
    """Rehearse V5 over a confirmed V4 batch in the disposable upgrade database."""
    setup="""
        BEGIN;
        DO $rehearsal$
        DECLARE s uuid:=gen_random_uuid(); a uuid:=gen_random_uuid(); b uuid;
                digest bytea:=sha256(convert_to(gen_random_uuid()::text,'UTF8'));
        BEGIN
            INSERT INTO wealth.principal VALUES(a);
            INSERT INTO wealth.space(id,name,kind) VALUES(s,'合成 V4 回填验收','PERSONAL');
            INSERT INTO wealth.membership(space_id,principal_id,can_post) VALUES(s,a,true);
            INSERT INTO wealth.access_token VALUES(digest,a,now()+interval '1 hour',NULL);
            PERFORM set_config('wealth.credential_digest',encode(digest,'hex'),true);
            PERFORM wealth.register_account(s,'bank','银行','LIQUID','2026-01-01',0);
            PERFORM wealth.register_account(s,'salary','工资','REVENUE',NULL,NULL);
            b:=wealth.stage_statement(s,'fixture','january','bank','2026-01-01','2026-01-31',0,123,
                '[{"externalId":"entry","bookedOn":"2026-01-02","label":"工资","amountFen":"123","counterAccountId":"salary"}]');
            PERFORM wealth.confirm_statement(s,b,'{}');
        END $rehearsal$;
        SET CONSTRAINTS ALL IMMEDIATE;
    """
    check="""
        SELECT o.external_id, e.source_ref, p.amount_fen, b.receipts->0->>'eventId'=o.event_id
          FROM wealth.observation o JOIN wealth.statement_import b ON (b.space_id,b.id)=(o.space_id,o.batch_id)
          JOIN wealth.event e ON (e.space_id,e.id)=(o.space_id,o.event_id)
          JOIN wealth.posting p ON p.space_id=o.space_id AND p.event_id=o.event_id AND p.account_id=b.account_id;
        ROLLBACK;
    """
    observed=instance.sql(setup+migration.read_text()+check,db=database)
    assert observed=="entry\tstatement/fixture/bank/entry\t123\tt", observed
    print("PASS V4 receipt backfilled to one observation with unchanged source, amount and event ID")
