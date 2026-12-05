from concurrent.futures import ThreadPoolExecutor

from ledger.reports import daily, monthly

# Each request is handled on a pool thread.
pool = ThreadPoolExecutor(max_workers=8)


def handle(kind, arg):
    return pool.submit(monthly.monthly_totals if kind == "monthly" else daily.daily_totals, arg)
