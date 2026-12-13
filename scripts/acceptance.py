"""End-to-end M0 checks. All databases, identities, and fixtures are disposable."""
import hashlib
import json
import os
from pathlib import Path
import shutil
import subprocess
from collections import defaultdict
from concurrent.futures import ThreadPoolExecutor

from check_golden_ledger import check
from synthetic import load_synthetic
from statement_acceptance import verify_statements
from sync_acceptance import verify_sync
from ledger_acceptance import verify_report, verify_writes, verify_upgrade
from dev import ROOT, http


def ledger(db, identity, other):
    space=identity[2]
    fixture,ids=load_synthetic(db.base,identity)
    rows = db.sql(f"""SELECT substring(e.source_ref from 11),p.account_id,p.amount_fen FROM wealth.event e
        JOIN wealth.posting p ON (p.space_id,p.event_id)=(e.space_id,e.id)
        WHERE e.space_id='{space}' AND e.source_ref LIKE 'synthetic/%'
        ORDER BY e.booked_on,p.line_no""")
    posted = defaultdict(list)
    for line in rows.splitlines():
        event, account, fen = line.split("\t")
        posted[event].append((account, int(fen)))
    check(fixture, posted)
    event_sql = "INSERT INTO wealth.event(space_id,id,source_ref,booked_on) "
    event = event_sql + f"VALUES ('{space}','bad','new-ref',CURRENT_DATE);"
    posting = f"INSERT INTO wealth.posting VALUES ('{space}','bad',1,'bank',100);"
    db.sql("BEGIN;" + event + "COMMIT;", expect="23514")
    db.sql("BEGIN;" + event + posting + "COMMIT;", expect="23514")
    db.sql("BEGIN;" + event + posting + f"INSERT INTO wealth.posting VALUES ('{space}','bad',2,'bank',-99);"
           + "COMMIT;", expect="23514")
    db.sql("BEGIN;" + event + posting.replace("100);", "0);") + "COMMIT;", expect="23514")
    db.sql(event_sql + f"VALUES ('{space}','repeat','synthetic/card-purchase',CURRENT_DATE)", expect="23505")
    db.sql(f"UPDATE wealth.posting SET amount_fen=1 WHERE space_id='{space}'", expect="23514")
    db.sql(f"DELETE FROM wealth.event WHERE space_id='{space}'", expect="23514")
    db.sql(f"""INSERT INTO wealth.posting VALUES ('{space}','{ids["salary"]}',3,'bank',1)""", expect="23514")
    db.sql("BEGIN;" + event.replace(space, other) + posting.replace(space, other) + "COMMIT;", expect="23503")
    assert db.sql("select count(*) from wealth.event") == str(len(fixture["events"]))
    verify_report(db,identity,fixture,ids)
    print("PASS commit-time balance, empty/zero postings, trace uniqueness, immutable entries, cross-space FK")
    return ids


def permissions(db, identity, alternate):
    token, who, space = identity
    other_token, other_who, other = alternate

    def get(path, bearer=None, extra=None):
        return http(db.base, path, bearer, extra)
    assert get("/api/v1/spaces")[0] == 401
    assert get("/api/v1/spaces", "invalid")[0] == 401
    assert get("/api/v1/spaces", "x"*43)[0] == 401
    assert get("/api/v1/spaces/"+other, token)[0] == 404
    assert get("/api/v1/spaces/"+space, other_token)[0] == 404
    assert get("/api/v1/spaces/invalid", token)[0] == 400
    assert get("/health/live", extra={"Accept":"text/csv"})[0] == 406

    def visible(pair):
        bearer, expected = pair
        status, headers, body = get("/api/v1/spaces", bearer, {"X-Space-Id": other, "X-User-Id": other_who})
        assert status == 200 and headers["Cache-Control"] == "no-store"
        assert [row["id"] for row in json.loads(body)] == [expected]
    with ThreadPoolExecutor(max_workers=8) as pool:
        list(pool.map(visible, [(token, space), (other_token, other)] * 12))

    db.sql(f"INSERT INTO wealth.membership VALUES ('{other}','{who}')")
    assert json.loads(get("/api/v1/spaces/"+other, token)[2])["kind"] == "FAMILY"
    db.sql(f"DELETE FROM wealth.membership WHERE principal_id='{who}' AND space_id='{other}'")
    assert get("/api/v1/spaces/"+other, token)[0] == 404
    assert db.sql("SELECT rolsuper OR rolbypassrls OR rolcreaterole FROM pg_roles WHERE rolname=current_user",
                  role="wealth_app") == "f"
    assert db.sql("SELECT count(*) FROM wealth.posting", role="wealth_app") == "0"
    assert db.sql(f"BEGIN; SET LOCAL wealth.principal_id='{who}'; SELECT count(*) FROM wealth.posting; COMMIT;",
                  role="wealth_app") == "0"
    for bearer, expect_count in ((token, "25"), (other_token, "0")):
        digest = hashlib.sha256(bearer.encode()).hexdigest()
        rows = db.sql(f"BEGIN; SET LOCAL wealth.credential_digest='{digest}'; "
                      "SELECT count(*) FROM wealth.posting; COMMIT; SELECT count(*) FROM wealth.posting;",
                      role="wealth_app").splitlines()
        assert rows == [expect_count, "0"]
    db.sql("SELECT token_hash FROM wealth.access_token", role="wealth_app", expect="42501")
    db.sql("DELETE FROM wealth.posting", role="wealth_app", expect="42501")
    digest = hashlib.sha256(other_token.encode()).hexdigest()
    target = f"WHERE token_hash=decode('{digest}','hex')"
    db.sql("UPDATE wealth.access_token SET expires_at=now()-interval '1 second' " + target)
    assert get("/api/v1/spaces", other_token)[0] == 401
    db.sql("UPDATE wealth.access_token SET expires_at=now()+interval '1 hour',revoked_at=now() " + target)
    assert get("/api/v1/spaces", other_token)[0] == 401
    print("PASS two tenants, concurrent pooled reads, membership changes, role privileges, expiry and revocation")


def verify(db, identity):
    verify_upgrade(db)
    from finance_acceptance import verify as finance
    alternate = db.issue("另一个合成家庭", "FAMILY")
    db.migrate()
    assert db.sql("SELECT version FROM flyway_schema_history WHERE success ORDER BY installed_rank").splitlines() == ["1", "2", "3", "4", "5", "6"]
    print("PASS Flyway first migration, checksum validation and repeat run")
    ids=ledger(db, identity, alternate[2])
    permissions(db, identity, alternate)
    verify_writes(db,identity,ids)
    verify_statements(db,identity)
    verify_sync(db, identity)
    finance(db,identity)
    from wealth_acceptance import verify as wealth
    wealth(db,identity)
    for path, content in (("/", "我的空间"), ("/manifest.webmanifest", "standalone"), ("/app.svg", "<svg")):
        status, _, body = http(db.base, path)
        assert status == 200 and content in body.decode()
    chrome = os.getenv("CHROME_BIN") or shutil.which("google-chrome") or shutil.which("chromium")
    if not chrome and Path("/Applications/Google Chrome.app/Contents/MacOS/Google Chrome").is_file():
        chrome = "/Applications/Google Chrome.app/Contents/MacOS/Google Chrome"
    if not chrome:
        raise RuntimeError("Set CHROME_BIN to the Chromium/Chrome executable for the browser smoke test.")
    subprocess.run(["node", "browser-test.mjs"], cwd=ROOT/"web", check=True,
                   env={**os.environ, "CHROME_BIN":chrome, "WEALTH_TEST_URL":db.base,
                        "WEALTH_TEST_BEARER":identity[0], "WEALTH_TEST_SPACE":identity[2]})
    from wealth_acceptance import browser, restore
    browser(db,chrome)
    restore(db)
    db.stop_database()
    assert http(db.base, "/health/ready")[0] == 503
    assert http(db.base, "/health/live")[0] == 200
    print("PASS database outage: readiness 503, liveness 200")
