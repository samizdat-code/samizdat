from datetime import date

from ledger import fx


def write_report(day, avg):
    print(f"{day.isoformat()} {avg:.6f}")


def nightly(day=None):
    """The nightly export: the average exchange rate for `day`, written to the report."""
    day = day or date.today()
    rates = fx.rates_for(day)
    total = sum(r for _, r in rates)
    avg = total / len(rates)
    write_report(day, avg)
    return avg
