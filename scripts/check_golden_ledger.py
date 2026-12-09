"""Independent integer-fen oracle for WealthOS M0 synthetic data."""
import json
from collections import Counter
from pathlib import Path

FIXTURE = Path(__file__).resolve().parents[1] / "fixtures/m0-cny.json"


def check(fixture, posted):
    accounts = fixture["accounts"]
    balances = dict.fromkeys(accounts, 0)
    events = fixture["events"]
    assert len({event["id"] for event in events}) == len(events) == len(posted)
    liquid = {"bank", "wallet"}
    consumption = {"groceries", "dining", "travel"}
    opening_liquid = 0
    for event in events:
        lines = posted[event["id"]]
        assert list(map(tuple, lines)) == list(map(tuple, event["postings"])), event["id"]
        assert len(lines) >= 2 and sum(amount for _, amount in lines) == 0, event["id"]
        movement = Counter()
        for account, amount in lines:
            assert account in accounts and type(amount) is int and amount != 0
            movement[account] += amount
            balances[account] += amount
        cash_change = sum(movement[a] for a in liquid)
        assert sum(movement[a] for a in consumption) == event["consumption_fen"], event["id"]
        assert cash_change == event["liquid_delta_fen"], event["id"]
        if event["id"] == "opening-balance":
            opening_liquid = cash_change
    assert balances == fixture["expected_balances_fen"], balances
    classes = Counter()
    for account, amount in balances.items():
        classes[accounts[account]] += amount
    cash = sum(balances[a] for a in liquid)
    metrics = dict(income=-classes["INCOME"], consumption=sum(balances[a] for a in consumption),
                   financial_fees=balances["interest"], liquid_assets=cash,
                   liquid_change_excluding_opening=cash-opening_liquid,
                   investment_assets=balances["brokerage"], liabilities=-classes["LIABILITY"],
                   net_worth=classes["ASSET"]+classes["LIABILITY"],
                   surplus=-classes["INCOME"]-classes["EXPENSE"])
    assert metrics == fixture["expected_metrics_fen"], metrics
    print(f"PASS {len(events)} events / {sum(map(len, posted.values()))} postings / "
          f"{len(balances)} balances / {len(metrics)} metrics")


if __name__ == "__main__":
    data = json.loads(FIXTURE.read_text())
    check(data, {event["id"]: event["postings"] for event in data["events"]})
