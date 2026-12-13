"""Offline adapter. Run under personal-finance 0.4.0, never against a live database.

    python scripts/convert_statement.py --self-test
    python scripts/convert_statement.py --config CONFIG --input FILE --out NEW_DIR

The private JSON config contains month (YYYY-MM), provider, reference, accountId,
openingFen and closingFen (signed strings), optionally bindings {payment method:
actual account id}, counterAccounts {external id: category id} and columns
{external_id: original column, booked_on: ..., amount: ..., currency: ..., description: ...}.
Generic amounts are signed CNY yuan. The produced statement.csv and optional
channel.json require human confirmation in the finance workspace.
"""
import argparse
import calendar
import csv
import json
import os
import re
from datetime import date
from io import StringIO
from pathlib import Path

from wealth import db, exports


def require(condition):
    if not condition:
        raise ValueError("Input requires review")


def mapped_csv(raw, columns):
    fields = ("external_id", "booked_on", "amount", "currency", "description")
    require(set(columns) == set(fields) and len(set(columns.values())) == len(fields))
    rows = csv.DictReader(StringIO(raw.decode("utf-8-sig"), newline=""), strict=True)
    names = rows.fieldnames or []
    require(len(set(names)) == len(names) and set(columns.values()) <= set(names))
    output = StringIO(newline="")
    writer = csv.writer(output)
    writer.writerow(fields)
    for row in rows:
        require(None not in row and all(row[columns[key]] is not None for key in fields))
        writer.writerow([row[columns[key]] for key in fields])
    return output.getvalue().encode()


def code(value):
    require(isinstance(value, str) and re.fullmatch(r"[A-Za-z0-9_-]{1,64}", value))
    return value


def convert(raw, config):
    require(len(raw) <= 8_000_000)
    provider = code(config["provider"])
    account = code(config["accountId"])
    month = config["month"]
    require(len(provider) <= 32 and re.fullmatch(r"\d{4}-\d\d", month))
    first = date.fromisoformat(month+"-01")
    last = first.replace(day=calendar.monthrange(first.year,first.month)[1])
    for key in ("openingFen","closingFen"):
        require(re.fullmatch(r"0|-?[1-9][0-9]{0,18}", config[key]) and
                -(2**63) <= int(config[key]) < 2**63)
    if "columns" in config:
        raw = mapped_csv(raw, config["columns"])
    mapping = {exports.norm(k):code(v) for k,v in config.get("bindings",{}).items()}
    require(len(mapping) == len(config.get("bindings",{})))
    bill = exports.read(raw, month=month, bindings=mapping)
    require(len(bill.rows) <= 500)
    channel = []
    output = StringIO(newline="")
    writer = csv.writer(output)
    writer.writerow(["wealthos-v1",provider,code(config["reference"]),account,
                     first,last,config["openingFen"],config["closingFen"]])
    writer.writerow(["external_id","booked_on","label","amount_fen","counter_account_id"])
    seen = set()
    skipped = 0
    count = 0
    for row in bill.rows:
        if row.get("role") == "ignored":
            skipped += 1
            continue
        require(not row.get("needs_check") and not row.get("error") and row["currency"]=="CNY")
        require(row.get("role") != "unmapped")
        external = row["external_id"]
        if bill.source != "generic":
            external = external.removeprefix(bill.source+":")
        code(external)
        require(external not in seen)
        seen.add(external)
        day = db.day(row["booked_on"])
        require(first.isoformat() <= day <= last.isoformat())
        require(re.fullmatch(r"-?[0-9]+(?:[.][0-9]{1,2})?", row["amount"]))
        amount = db.minor(row["amount"])
        label = row["description"].strip()
        require(amount and 0 < len(label) <= 120 and not re.search(r"[\r\n\x00]",label))
        if row.get("role") == "channel":
            funding = code(row["peer"])
            require(funding != account and bill.source in ("wechat", "alipay"))
            channel.append(dict(accountId=funding, externalId=external, bookedOn=day,
                                label=label,amountFen=str(amount)))
            continue
        counter = config.get("counterAccounts",{}).get(external)
        writer.writerow([external,day,label,amount,code(counter) if counter else ""])
        count += 1
    body = output.getvalue()
    require(len(body.encode("utf-16-le")) <= 262144)
    evidence = dict(contract="wealthos.channel.v1", provider=bill.source, rows=channel)
    return body,evidence,(count,len(channel),skipped,bill.outside)


def save(directory, statement, evidence):
    dest = directory.resolve()
    require(not any((p/".git").exists() for p in dest.parents))
    dest.mkdir(mode=0o700)
    files = {"statement.csv":statement}
    if evidence["rows"]:
        files["channel.json"]=json.dumps(evidence,ensure_ascii=False)
    for name,value in files.items():
        with os.fdopen(os.open(dest/name,os.O_CREAT|os.O_EXCL|os.O_WRONLY,0o600),"wb") as f:
            f.write(value.encode())


def self_test():
    source=Path(exports.__file__).parent/"examples/synthetic/native-august"
    checks=[("wx","wechat.xlsx",50000,48150,(1,3,1,0)),
            ("ali","alipay.csv",30000,28000,(2,1,0,0)),
            ("card","card.csv",-10000,-18610,(6,0,0,0)),
            ("bank","bank.csv",200000,490000,(2,0,0,0))]
    for acct,file,opening,closing,counts in checks:
        config=dict(provider="synthetic",accountId=acct,month="2026-08",reference="demo",
                    openingFen=str(opening),closingFen=str(closing),
                    bindings={"合成银行信用卡(1234)":"card"})
        raw=(source/file).read_bytes()
        result,evidence,tally=convert(raw,config)
        assert tally==counts
        assert all(x["accountId"]=="card" for x in evidence["rows"])
        assert sum(int(r[3]) for r in list(csv.reader(StringIO(result)))[2:])==closing-opening
    config["columns"]=dict(external_id="id",booked_on="day",amount="delta",currency="ccy",description="name")
    generic=b"id,day,delta,ccy,name\nx,2026-08-15,-12.51,CNY,test"
    assert "-1251" in convert(generic,config)[0]
    for invalid in (generic.replace(b"CNY",b"USD"), generic.replace(b"12.51",b"12.511"),
                    generic+generic[generic.index(b"\n"):]):
        try:
            convert(invalid,config)
        except ValueError:
            pass
        else:
            raise AssertionError("invalid statement accepted")
    print("PASS synthetic native WeChat XLSX, Alipay and card CSV, generic mapping,"
          " signed deltas, channel separation and invalid inputs")


def main():
    parser=argparse.ArgumentParser(description=__doc__,formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("--self-test",action="store_true")
    for key in ("config","input","out"):
        parser.add_argument("--"+key,type=Path)
    options=parser.parse_args()
    if options.self_test:
        self_test()
        return
    if not all((options.input,options.config,options.out)):
        parser.error("--input, --config and --out are required")
    try:
        require(options.input.stat().st_size<=8_000_000 and options.config.stat().st_size<=131072)
        body,evidence,counts=convert(options.input.read_bytes(),json.loads(options.config.read_text("utf-8")))
        save(options.out,body,evidence)
    except (OSError,ValueError,TypeError,KeyError,AttributeError,OverflowError,csv.Error):
        parser.error("请核对格式、账户、付款方式映射和人民币明细。输出须为 Git 外的新目录。")
    print("待审流水 %d，待关联回单 %d，未成交 %d，其他月份 %d" % counts)


if __name__=="__main__":
    main()
