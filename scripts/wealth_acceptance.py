"""Run inside the normal disposable DB. V1_DEMO_DIR is an optional real Python producer export."""
import base64
import json
import os
from pathlib import Path
import subprocess
import tempfile
import time
from concurrent.futures import ThreadPoolExecutor

from dev import http
from synthetic import api, load_synthetic


def issue_files(root):
    """Generate an ephemeral signer, never put the private key in Git, output or argv."""
    private = root / "signing"
    def openssl(*args):
        return subprocess.check_output(["openssl", *args], stderr=subprocess.PIPE)
    openssl("genpkey","-algorithm","Ed25519","-out",private)
    key=openssl("pkey","-in",private,"-pubout","-outform","DER")[-32:]
    (root/"public.txt").write_text(base64.b64encode(key).decode())

    def sign(file, revision, rate, golden=False, status="verified", edit=None):
        tick="2026-01-13T08:00:00Z"
        fx=[dict(at=tick,source="fixture",version=str(revision),to="CNY",**{"from":c,"rate":r})
            for c,r in (("USD",str(rate)),("HKD","0.9"))]
        balances=[("CNY","20000","0","20000","0"),("HKD","5000","0","4500","0"),
                  ("USD","1000","2000","7000","14000")] if golden else [("CNY","160000","0","160000","0")]
        cash=[dict(currency=c,cashMinor=a,debtMinor=d,cashFen=b,debtFen=e) for c,a,d,b,e in balances]
        stocks=[("NASDAQ","AAPL","USD",str(rate*10000))]
        if golden:
            stocks.append(("HKEX","00700","HKD","90000"))
        positions=[dict(exchange=x,symbol=code,currency=c,quantity="0.5",price="200" if c=="USD" else "2000",
            marketMinor="10000" if c=="USD" else "100000",costMinor="8000",marketFen=fen,valuedAt=tick,
            securityId=x+":"+code,shareClass="ORDINARY",issuerId="fixture",name="合成证券",review="待复核",
            valuation="未确认",evidence="fixture") for x,code,c,fen in stocks]
        assets=191500 if golden else 160000+rate*10000
        a=dict(id="broker",name="示例券商",cash=cash,positions=positions,assetsFen=str(assets),
            debtFen="14000" if golden else "0",netFen="177500" if golden else str(assets),gaps=[],
            flowFen="0" if revision>1 else None,fxEffectFen="10000" if revision==2 else None)
        payload=dict(demo=True,contract="wealthos.investment.v2",producer="fixture",scope="family",snapshotId=file,
            revision=str(revision),fxVersion=str(revision),researchVersion="1",asOf=tick,
            knownAt=tick,statementDate="2026-01-13",evidence="synthetic",status=status,gaps=[],fx=fx,accounts=[a])
        if edit: edit(payload)
        raw=json.dumps(payload,sort_keys=True,separators=(",",":")).encode()
        (root/"unsigned").write_bytes(raw)
        signature=openssl("pkeyutl","-sign","-rawin","-inkey",private,"-in",root/"unsigned")
        (root/(file+".json")).write_text(json.dumps(dict(payload=base64.b64encode(raw).decode(),
            signature=base64.b64encode(signature).decode())))
    sign("m2",1,7)
    sign("m2-update",2,8)
    sign("golden",1,7,True)
    sign("stale",3,8,status="stale")
    def nav_only(doc):
        doc["gaps"]=["nav-only"]
        doc["accounts"][0].update(positions=[],cash=[],assetsFen=None,debtFen=None,gaps=["nav-only"])
    sign("nav",4,8,status="nav_only",edit=nav_only)
    def position(doc):
        return doc["accounts"][0]["positions"][0]
    sign("identity",1,7,edit=lambda doc:position(doc).update(securityId="HKEX:00700"))
    sign("bad-partial",1,7,status="partial",edit=lambda doc:position(doc).update(symbol="00700.HK"))
    sign("bad-share",1,7,edit=lambda doc:position(doc).update(shareClass="H"))
    sign("bad-price",1,7,edit=lambda doc:position(doc).update(price="200.000000001"))
    sign("other-space",1,7,edit=lambda doc:doc.update(demo=False))
    def missing_quote(doc):
        doc["gaps"]=["missing-quote:NASDAQ:AAPL"]
        doc["accounts"][0].update(assetsFen=None,netFen=None,gaps=doc["gaps"])
        position(doc).update(price=None,marketMinor=None,marketFen=None,valuedAt=None)
    def missing_fx(doc):
        doc["fx"]=[]
        doc["gaps"]=["missing-fx:USD"]
        doc["accounts"][0].update(assetsFen=None,netFen=None,gaps=doc["gaps"])
        position(doc).update(marketFen=None)
    sign("missing-quote",5,8,status="partial",edit=missing_quote)
    sign("missing-fx",6,8,status="partial",edit=missing_fx)
    private.unlink()


def mapping(root,asset="brokerage",transit=False):
    return dict(producer="fixture",scope="family",publicKey=(root/"public.txt").read_text().strip(),
                accounts=[dict(id="broker",asset=asset,debt=None,transit=transit)])


def check_feed(db,root):
    def packet(key): return json.loads((root/(key+".json")).read_bytes())
    user=db.issue("估值验收")
    load_synthetic(db.base,user)
    reader=db.issue_reader(user[2])
    def call(*args,**kwargs): return api(db.base,user,*args,**kwargs)
    api(db.base,reader,"coverage",mapping(root),403)
    call("coverage",mapping(root))
    assert call("wealth-sync")["netFen"] is None
    packet1=packet("m2")
    call("investments",{**packet1,"signature":"bad"},422)
    if (root/"identity.json").exists():
        initial=call("wealth-sync")["version"]
        for invalid in ("identity","bad-partial","bad-price","bad-share","other-space"):
            call("investments",packet(invalid),422)
        assert call("wealth-sync")["version"]==initial
    version=call("investments",packet1)["version"]
    assert call("investments",packet1)["version"]==version
    call("investments",packet("golden"),409)
    before=call("wealth-sync")
    assert before["netFen"]=="1716000" and before["bookCoveredFen"]=="200000"
    assert before["manifest"]["ledger"]=="22"
    assert call("wealth-sync",query=dict(after=version,waitSeconds=0),status=204) is None
    call("wealth-sync",query=dict(after=int(version)+1,waitSeconds=0),status=409)
    with ThreadPoolExecutor(max_workers=3) as pool:
        result=pool.submit(api,db.base,reader,"wealth-sync",query=dict(after=version,waitSeconds=6))
        time.sleep(.25)
        updates=list(pool.map(lambda _: call("investments",packet("m2-update")),range(2)))
        after=result.result()
        assert updates[0]==updates[1] and int(after["version"])==int(version)+1
        assert after["netFen"]=="1726000" and after["manifest"]["ledger"]=="22"
        assert after["manifest"]["fx"]!=before["manifest"]["fx"]
        assert after["history"][0]["netFen"]=="1716000"
    for topic in ("spending","cash","change","review"):
        item=call("insights",query=dict(topic=topic))
        assert item["version"]==after["version"] and item["evidence"]
        if topic=="cash": assert "2000.00" in item["answer"]
        if topic=="spending": assert "1540.00" in item["answer"] and item["gaps"]
        if topic=="change": assert "汇率贡献 ¥100.00" in item["answer"] and "损益 ¥0.00" in item["answer"],item["answer"]
        if topic=="review": assert "AAPL" in item["answer"] or "合成" in item["answer"] or "复核" in item["answer"]
        if not item["configured"]:
            offline=call("insights",{},query=dict(topic=topic))
            assert not offline["configured"] and offline["state"]=="unconfigured" and item["answer"]==offline["answer"]
    plan=dict(month="2026-01",budgetFen="500000",goalFen="5000000",due="2026-01-20",
              reservedFen="90000",essentialFen="300000",shockPct="25")
    api(db.base,reader,"plan",plan,403)
    call("plan",{**plan,"shockPct":"101"},422)
    assert call("plan",plan)==call("plan",plan)
    assert call("wealth-sync")["plan"]==plan
    call("coverage",mapping(root,transit=True))
    assert call("wealth-sync")["netFen"] is None
    call("coverage",mapping(root))
    if (root/"stale.json").exists():
        for file in ("stale","nav","missing-quote","missing-fx"):
            call("investments",packet(file))
            incomplete=call("wealth-sync")
            assert incomplete["netFen"] is None and incomplete["gaps"]
            assert not any(incomplete["allocation"].values())
            account=incomplete["investment"]["accounts"][0]
            if file=="nav": assert not account["cash"] and not account["positions"] and account["netFen"]=="240000"
            if file=="missing-fx": assert account["positions"][0]["marketMinor"]=="10000"
        print("PASS conflicting identity, wrong share class, precision and demo isolation. Stale, NAV-only, missing price/FX retain gaps")
    small=db.issue("多币种验收")
    def run(*args,**kw): return api(db.base,small,*args,**kw)
    for code,group,value in (("bank","LIQUID","50000"),("brokerage","INVESTMENT","0"),("capital","CAPITAL",None)):
        row=dict(id=code,label=code,group=group)
        if value is not None: row.update(openingOn="2026-01-01",openingFen=value)
        run("accounts",row,201)
    run("events",dict(kind="OPENING",sourceRef="open",bookedOn="2026-01-01",label="合成期初",
        postings=[dict(accountId="bank",amountFen="50000"),dict(accountId="capital",amountFen="-50000")]),201)
    run("coverage",mapping(root))
    run("investments",packet("golden"))
    run("investments",packet("golden"))
    exact=run("wealth-sync")
    assert [exact[k] for k in ("assetsFen","debtFen","netFen")]==["241500","14000","227500"]
    api(db.base,(user[0],None,small[2]),"wealth-sync",status=404)
    print("PASS signed three-currency assets 1915/debt 140/net 1775 + bank 500 = 2275, replacement 17160, isolated FX wakeup 17260, transit, conflicts and replay")


def verify(db,identity):
    with tempfile.TemporaryDirectory() as tmp:
        issue_files(Path(tmp))
        check_feed(db,Path(tmp))
    if os.getenv("V1_DEMO_DIR"):
        check_feed(db,Path(os.environ["V1_DEMO_DIR"]))
        bridge(db,Path(os.environ["V1_DEMO_DIR"]))
        print("PASS real Python investment producer to Java and PostgreSQL")
    user=db.issue("设备测试")
    load_synthetic(db.base,user)
    def call(*args,**kw): return api(db.base,user,*args,**kw)
    assert db.sql("select count(*) from wealth.revision",role="wealth_app")=="0"
    for kind in ("DISPLAY","READER"):
        args=dict(label="合成设备",kind=kind,hours=2)
        call("devices",{**args,"hours":721},422)
        device=call("devices",args)
        assert device["id"] in [d["id"] for d in call("devices")]
        def code(path): return http(db.base,path,device["token"])[0]
        if kind=="DISPLAY":
            res=http(db.base,"/api/v1/display",device["token"])
            assert res[0]==200 and set(json.loads(res[2]))=={"netFen","availableFen","surplusFen","incomplete","period","demo","version"}
            for path in ("","/"+user[2]+"/ledger-sync","/"+user[2]+"/wealth-sync"):
                assert code("/api/v1/spaces"+path)==401
        else:
            assert code("/api/v1/display")==401
            api(db.base,(device["token"],None,user[2]),"devices",args,403)
            assert code("/api/v1/spaces")==200
        call("devices/"+device["id"]+"/revoke",{})
        assert code("/api/v1/display")==code("/api/v1/spaces")==401
    print("PASS restricted display, reader, device TTL limits and revocation")


def browser(db,chrome):
    """Synthetic identities only. The dashboard never receives the owner secret."""
    empty=db.issue("空白验收")
    owner=db.issue("三市场验收")
    base=db.base
    load_synthetic(base,owner)
    with tempfile.TemporaryDirectory() as temp:
        root=Path(temp)
        if os.getenv("V1_DEMO_DIR"):
            root=Path(os.environ["V1_DEMO_DIR"])
        else:
            issue_files(root)
        api(base,owner,"coverage",mapping(root))
        for name in ("m2","m2-update"):
            api(base,owner,"investments",json.loads((root/(name+".json")).read_bytes()))
    summary=api(base,owner,"devices",dict(label="展示测试",kind="DISPLAY",hours=1))
    env={**os.environ,"CHROME_BIN":chrome,"URL":base,"EXAMPLE":owner[0],"EMPTY":empty[0],"PANEL":summary["token"]}
    subprocess.run(["node","wealth-test.mjs"],cwd=Path(__file__).resolve().parents[1]/"web",env=env,check=True)

    if os.getenv("V1_JOURNEY_DIR"):
        series=db.issue("三市场演示")
        load_synthetic(base,series,Path(os.environ["V1_JOURNEY_DIR"]))
        view=api(base,series,"wealth-sync")
        assert view["demo"] and view["netFen"]=="10406176" and len(view["history"])==14
        assert view["allocation"]==dict(cn="5009000",hk="1590400",us="1879200",other="1983256")
        assert sum(map(int,view["allocation"].values()))==int(view["assetsFen"])
        delta=view["attribution"]
        assert delta==dict(month="2026-01",changeFen="1598143",surplusFen="636000",profitFen="991533",
                           cnFen="884000",hkFen="-49640",usFen="157173",fxFen="-29390",otherFen="0")
        assert sum(int(delta[k+"Fen"]) for k in ("surplus","cn","hk","us","fx","other"))==int(delta["changeFen"])
        subprocess.run(["node","dashboard-test.mjs"],cwd=Path(__file__).resolve().parents[1]/"web",
                       env={**env,"EXAMPLE":series[0]},check=True)


def bridge(db,root):
    """Exercise the independent investment CLI and Swift writer via their public contracts."""
    if os.getenv("WEALTH_SWIFT_LIVE"):
        writer=db.issue("Swift V1 synthetic")
        file=db.state/"swift-input"
        with os.fdopen(os.open(file,os.O_CREAT|os.O_EXCL|os.O_WRONLY,0o600),"w") as f:
            f.write(str(db.port)+"\n"+writer[0])
        subprocess.run([os.environ["WEALTH_SWIFT_LIVE"],"--write-v1",file],check=True)
        file.unlink(missing_ok=True)
    if not os.getenv("V1_INVESTMENT_PY"): return
    user=db.issue("三市场联调")
    base=db.base
    load_synthetic(base,user)
    def call(*args,**kw):return api(base,user,*args,**kw)
    call("accounts",dict(id="extra",label="第二个合成账户",group="INVESTMENT",openingOn="2026-01-01",openingFen="0"),201)
    cover=mapping(root)
    cover["accounts"].append(dict(id="second",asset="extra",debt=None,transit=False))
    call("coverage",cover)
    key=db.state/"broker-acceptance"
    with os.fdopen(os.open(key,os.O_CREAT|os.O_EXCL|os.O_WRONLY,0o600),"w") as f:f.write(user[0])
    def cli(command,*opts):
        subprocess.run([os.environ["V1_INVESTMENT_PY"],"-m","investment_ledger.wealth_v2",command,
            "--origin",base,"--space",user[2],"--token-file",key,*opts],
            env={**os.environ,"PYTHONPATH":os.getenv("V1_INVESTMENT_PATH","")},check=True)
    cli("publish","--signed",root/"markets.json","--public-key",root/"public.txt")
    snapshot=call("wealth-sync")
    assert snapshot["netFen"]=="1753500",snapshot["gaps"]
    ids={p["symbol"]:p["securityId"] for a in snapshot["investment"]["accounts"] for p in a["positions"]}
    assert {"00700","BRK.B","AAPL"}<=ids.keys() and len(ids)>=4
    call("review-drafts",dict(version=snapshot["version"],securityId=ids["BRK.B"],note="核查合成数据"))
    file=db.state/"pending.json"
    cli("drafts","--out",file)
    assert "pending" in file.read_text()
    key.unlink()
    print("PASS Python CLI → authenticated Java endpoint → two brokers / three markets → pending review export")


def restore(db):
    """A logical backup of the disposable synthetic cluster restored to an empty DB."""
    db.sql("CREATE DATABASE wealth_recovery OWNER wealth_owner",role="bootstrap",db="postgres")
    env={**os.environ,"PGHOST":"127.0.0.1","PGPORT":str(db.pg_port),"PGUSER":"wealth_owner",
         "PGPASSWORD":db.passwords["wealth_owner"]}
    backup=db.state/"rehearsal.dump"
    subprocess.run([db.bin/"pg_dump","-Fc","-f",backup,"wealth"],env=env,check=True)
    subprocess.run([db.bin/"pg_restore","--exit-on-error","-d","wealth_recovery",backup],env=env,check=True)
    for relation in ("event","posting","revision","device","membership","statement_import"):
        sql=f"select count(*),md5(string_agg(md5(row_to_json(t)::text),'' order by md5(row_to_json(t)::text))) from wealth.{relation} t"
        assert db.sql(sql)==db.sql(sql,db="wealth_recovery")
    assert db.sql("select count(*) from wealth.revision",role="wealth_app",db="wealth_recovery")=="0"
    backup.unlink()
    print("PASS isolated pg_dump/pg_restore, frozen valuation and journal digests, restored RLS")
