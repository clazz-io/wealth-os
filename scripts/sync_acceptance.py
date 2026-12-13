"""Verify the mobile long poll across real commits and RLS changes."""
from concurrent.futures import ThreadPoolExecutor
import json
import time

from dev import http
from statement_acceptance import stage
from synthetic import api, load_synthetic


def verify_sync(db, outsider):
    base = db.base
    owner = db.issue("同步验收", "FAMILY")
    path = f"/api/v1/spaces/{owner[2]}/ledger-sync"

    def read(after=None, wait=0, token=owner[0], status=200):
        params = f"?waitSeconds={wait}" + ("" if after is None else f"&after={after}")
        code, headers, body = http(base, path + params, token)
        assert code == status and headers["Cache-Control"] == "no-store", (code, status)
        if status == 200:
            return json.loads(body)
        if status == 204:
            assert not body

    read(token=None, status=401)
    read(token=outsider[0], status=404)
    read(0, wait=8, token=outsider[0], status=404)
    read(-1, status=400)
    read(0, wait=21, status=400)
    read(1, status=409)
    reader = db.issue_reader(owner[2])
    assert read(token=reader[0])["events"] == []
    api(base, reader, "accounts", dict(id="denied", label="只读", group="LIQUID"), 403)
    assert read()["events"] == []
    read(0, status=204)
    with ThreadPoolExecutor(max_workers=8) as pool:
        def observe(version, write):
            pending = pool.submit(read, version, 8)
            time.sleep(0.20)
            assert not pending.done()
            write()
            return pending.result(timeout=4)

        fixture, ids = load_synthetic(base, owner)
        first = read(0)
        assert first["contract"] == "wealthos.ledger.v1" and first["space"]["id"] == owner[2]
        assert first["space"]["kind"] == "FAMILY" and first["report"] == api(base, owner, "report")
        assert len(first["events"]) == len(fixture["events"]) == 12
        assert sum(len(e["postings"]) for e in first["events"]) == 25
        for total in first["report"]["metrics"]:
            metric = total["metric"]
            rows = {e["id"]: e["metrics"][metric] for e in first["events"] if metric in e["metrics"]}
            assert sum(map(int, rows.values())) == int(total["amountFen"])
            if metric == "credit_consumption":
                assert rows == {ids["card-purchase"]: "100000", ids["card-refund"]: "-20000"}
        version = int(first["report"]["version"])
        batch = stage(base, owner)
        read(version, status=204)
        seen = observe(version, lambda: api(base, owner, "statements/" + batch["id"] + "/confirm",
                                           {"accounts": {"sale-002": "dining"}}))
        assert int(seen["report"]["version"]) == version + 3 and len(seen["events"]) == 15
        assert seen["report"] == api(base, owner, "report")
        assert seen["report"]["from"] == "2026-02-01"
        version += 3
        # More parked clients than pool connections must still allow a writer.
        pending = [pool.submit(read, version, 8) for _ in range(6)]
        time.sleep(0.3)
        adjustment = dict(sourceRef="synthetic/mobile", bookedOn="2026-02-28", label="合成餐费",
                          kind="JOURNAL", postings=[dict(accountId="bank", amountFen="-350"),
                                                    dict(accountId="dining", amountFen="350")])
        receipt = api(base, owner, "events", adjustment, 201)
        for future in pending:
            snapshot = future.result(timeout=4)
            assert int(snapshot["report"]["version"]) == version + 1
            assert snapshot["events"][0]["id"] == receipt["id"]
        version += 1
        api(base, owner, "events", adjustment, 200)
        read(version, status=204)
        reverse = dict(sourceRef="synthetic/reverse", bookedOn="2026-02-28", label="撤销", originalId=receipt["id"])
        undo = observe(version, lambda: api(base, owner, "reversals", reverse, 201))
        assert any(e["reversesId"] == receipt["id"] for e in undo["events"])
        version += 1
        account = dict(id="reserve", label="备用账户", group="LIQUID")
        latest = observe(version, lambda: api(base, owner, "accounts", account, 201))
        assert latest["report"]["version"] == str(version + 1)
        assert any(not a["openingKnown"] for a in latest["report"]["accounts"])
        read(version + 1, wait=1, status=204)
        db.sql(f"INSERT INTO wealth.membership(space_id,principal_id) VALUES ('{owner[2]}','{outsider[1]}')")
        assert read(token=outsider[0]) == latest
        revoked = pool.submit(read, version + 1, 8, outsider[0], 404)
        time.sleep(0.3)
        assert not revoked.done()
        db.sql(f"DELETE FROM wealth.membership WHERE space_id='{owner[2]}' AND principal_id='{outsider[1]}'")
        api(base, owner, "accounts", {**account, "id": "another"}, 201)
        revoked.result(timeout=4)
    print("PASS versioned mobile snapshots, post-commit wakeup, 6 parked subscribers, gap and revocation")
