from ledger import fx
from ledger.db.session import connect


def store(conn, day, rates):
    conn.execute("create table if not exists rates (day text, ccy text, rate real)")
    conn.executemany("insert into rates values (?, ?, ?)", [(day.isoformat(), c, r) for c, r in rates])
    conn.commit()


def backfill(year, month):
    """Fetch the rates for every day of `month` and store them."""
    raise NotImplementedError
