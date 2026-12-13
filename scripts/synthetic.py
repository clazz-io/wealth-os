"""Seed the development workspace through the same authenticated HTTP API as a client."""
import json
from datetime import date, timedelta
from urllib.parse import urlencode
from check_golden_ledger import FIXTURE
from dev import http

ACCOUNTS = {
    "bank": ("银行存款","LIQUID","1000000"), "wallet": ("钱包余额","LIQUID","50000"),
    "brokerage": ("证券资金","INVESTMENT","0"), "card": ("信用卡","CREDIT_CARD","0"),
    "opening": ("期初权益","CAPITAL",None), "salary": ("工资收入","REVENUE",None),
    "groceries": ("日常采买","CONSUMPTION",None), "dining": ("餐饮","CONSUMPTION",None),
    "travel": ("交通","CONSUMPTION",None), "interest": ("融资利息","FINANCE_FEE",None)
}
LABELS = {
    "opening-balance":"期初余额", "salary":"工资到账", "card-purchase":"信用卡消费",
    "card-refund":"信用卡退款", "card-repayment":"信用卡还款", "wallet-transfer":"银行转入钱包",
    "brokerage-funding":"转入证券账户", "interest-paid":"融资利息", "wallet-meal":"钱包餐饮",
    "train-trip":"交通出行", "bank-groceries":"银行采买", "wallet-groceries":"钱包采买"
}


def api(base, identity, path, payload=None, status=200, query=None):
    token, _, space = identity
    url = f"/api/v1/spaces/{space}/{path}"
    if query:
        url += "?" + urlencode(query)
    code, _, body = http(base, url, token, payload=payload)
    if code != status:
        raise AssertionError(f"{path}: expected HTTP {status}, got {code}; {body[:400]!r}")
    return json.loads(body) if body else None


def load_synthetic(base, identity, journey=None):
    fixture=json.loads(FIXTURE.read_text())
    start=date(2026,1,1)
    opening=start-timedelta(days=1) if journey else start
    for code in fixture["accounts"]:
        label, group, initial = ACCOUNTS[code]
        account=dict(id=code,label=label,group=group)
        if initial is not None:
            account.update(openingOn=opening.isoformat(),openingFen=initial)
        api(base,identity,"accounts",account,201)
    ids={}
    if journey:
        from wealth_acceptance import mapping
        api(base,identity,"accounts",dict(id="extra",label="第二券商",group="INVESTMENT",openingOn=opening.isoformat(),openingFen="0"),201)
        cover=mapping(journey)
        cover["accounts"].append(dict(id="second",asset="extra",debt=None,transit=False))
        api(base,identity,"coverage",cover)
    def post(index,event):
        key=event["id"]
        receipt=api(base,identity,"events",dict(sourceRef="synthetic/"+key,
            bookedOn=(start+timedelta(days=index) if index else opening).isoformat(),label=LABELS[key],
            kind="OPENING" if key=="opening-balance" else "JOURNAL",
            postings=[dict(accountId=a,amountFen=str(f)) for a,f in event["postings"]]),201)
        ids[key]=receipt["id"]
    for index,event in enumerate(fixture["events"]):
        if journey and index==1:
            api(base,identity,"investments",json.loads((journey/"02.json").read_bytes()))
        post(index,event)
        if journey:
            n=1 if index==0 else index+2
            api(base,identity,"investments",json.loads((journey/f"{n:02d}.json").read_bytes()))
    if journey:
        api(base,identity,"investments",json.loads((journey/"14.json").read_bytes()))
    return fixture,ids
