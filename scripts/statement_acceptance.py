"""Exercise standard statement import and reconciliation over real HTTP and PostgreSQL."""
import json
from concurrent.futures import ThreadPoolExecutor
from dev import ROOT, http
from synthetic import api, load_synthetic

SAMPLE = (ROOT/"web/public/synthetic-statement.csv").read_text()


def stage(base, identity, csv=SAMPLE, status=200):
    code, _, body = http(base, f"/api/v1/spaces/{identity[2]}/statements", identity[0],
                        extra={"Content-Type":"text/plain; charset=utf-8"}, payload=csv)
    assert code == status, (code, body)
    return json.loads(body) if body else None


def verify_statements(db, outsider):
    base = db.base
    owner = db.issue("合成对账验收")
    load_synthetic(base,owner)
    initial = api(base,owner,"report")["version"]
    batch = stage(base,owner,SAMPLE.replace("wealthos-v1","\ufeffwealthos-v1").replace("\n","\r\n"))
    batch_path = "statements/" + batch["id"]
    assert batch["receipts"] is None and len(batch["rows"]) == 3
    assert next(r for r in batch["rows"] if r["externalId"]=="sale-001")["label"]=="午餐, 工作日"
    assert stage(base,owner)["id"] == batch["id"]
    assert api(base,owner,batch_path)==batch
    assert api(base,owner,"report")["version"] == initial
    api(base,owner,batch_path+"/reconciliation",status=409)

    reader = (outsider[0],outsider[1],owner[2])
    api(base,reader,batch_path,status=404)
    stage(base,reader,status=404)
    db.sql(f"INSERT INTO wealth.membership(space_id,principal_id) VALUES ('{owner[2]}','{reader[1]}')")
    assert api(base,reader,batch_path)==batch
    stage(base,reader,status=403)
    api(base,reader,batch_path+"/confirm",{"accounts":{"sale-002":"dining"}},403)

    error = stage(base,owner,SAMPLE.replace("2026-02-10","2026-02-30"),422)
    assert "第 5 行" in error["detail"], error
    stage(base,owner,SAMPLE.replace("1462000","1461999"),409)
    stage(base,owner,SAMPLE + "sale-002,2026-02-05,冲突,-1000,\n",422)
    stage(base,owner,SAMPLE.replace('"午餐, 工作日"','"坏引号"x',1),422)
    api(base,owner,batch_path+"/confirm",{"accounts":{}},422)
    api(base,owner,batch_path+"/confirm",{"accounts":{"sale-002":"missing"}},422)
    api(base,owner,batch_path+"/confirm",{"accounts":{"not-in-file":"dining"}},422)
    assert api(base,owner,batch_path)["receipts"] is None
    assert api(base,owner,"report")["version"]==initial

    review = {"accounts":{"sale-002":"dining","sale-001":"dining"}}
    with ThreadPoolExecutor(max_workers=4) as pool:
        replies = list(pool.map(lambda _: api(base,owner,batch_path+"/confirm",review),range(4)))
    receipts = replies[0]["receipts"]
    assert all(reply["receipts"]==receipts for reply in replies)
    assert len({receipt["eventId"] for receipt in receipts})==3
    assert all(receipt["created"] for receipt in receipts)
    assert int(api(base,owner,"report")["version"])-int(initial)==3
    assert stage(base,owner)["receipts"]==receipts
    assert api(base,owner,batch_path+"/confirm",{"accounts":{"sale-002":"dining"}})["receipts"]==receipts
    api(base,owner,batch_path+"/confirm",{"accounts":{"sale-002":"groceries"}},409)
    assert {r["externalId"] for r in receipts}=={"sale-001","sale-002","pay-001"}
    result = api(base,owner,batch_path+"/reconciliation")
    assert result["status"]=="MATCHED" and result["differenceFen"]=="0" and result["otherCount"]==0

    overlap = stage(base,owner,SAMPLE.replace("february-demo","february-overlap") +
                    'sale-001,2026-02-05,"午餐, 工作日",-1000,dining\n')
    replay = api(base,owner,f"statements/{overlap['id']}/confirm",review)["receipts"]
    assert all(not row["created"] for row in replay)
    assert {r["eventId"] for r in replay}=={r["eventId"] for r in receipts}

    changed = SAMPLE.replace("february-demo","overlap-conflict").replace("合成工资","不一致")
    changed += "a-new,2026-02-01,应回滚,-99,dining\n"
    conflict = stage(base,owner,changed)
    api(base,owner,f"statements/{conflict['id']}/confirm",review,409)
    assert int(api(base,owner,"report")["version"])-int(initial)==3

    event = api(base,owner,"events",dict(sourceRef="manual/bank-fee",bookedOn="2026-02-11",label="账本额外手续费",
        kind="JOURNAL",postings=[dict(accountId="bank",amountFen="-300"),dict(accountId="interest",amountFen="300")]),201)
    result = api(base,owner,batch_path+"/reconciliation")
    assert result["status"]=="DIFFERENCE" and result["differenceFen"]=="-300" and result["otherMovementFen"]=="-300"
    assert result["otherEvents"]==[dict(eventId=event["id"],bookedOn="2026-02-11",label="账本额外手续费",amountFen="-300")]
    detail=api(base,owner,"events",query={"eventId":event["id"],"version":result["version"]})
    assert detail["sourceRef"]=="manual/bank-fee" and len(detail["postings"])==2
    broken=stage(base,owner,SAMPLE.replace("february-demo","closing-difference").replace("1462000","1461900"))
    api(base,owner,f"statements/{broken['id']}/confirm",review)
    result=api(base,owner,f"statements/{broken['id']}/reconciliation")
    assert result["statementArithmeticDifferenceFen"]=="100" and result["differenceFen"]=="-200"

    api(base,owner,"accounts",dict(id="unknown",label="期初未确认",group="LIQUID"),201)
    empty=stage(base,owner,"wealthos-v1,synthetic,unknown-opening,unknown,2026-02-01,2026-02-28,0,0\n"+SAMPLE.splitlines()[1])
    api(base,owner,f"statements/{empty['id']}/confirm",{"accounts":{}})
    result=api(base,owner,f"statements/{empty['id']}/reconciliation")
    assert result["status"]=="OPENING_UNKNOWN" and result["differenceFen"] is None
    print("PASS statement preview, malformed/duplicate rows, manual mapping, concurrent confirm, overlap, atomic rollback, reconciliation and source trace")
