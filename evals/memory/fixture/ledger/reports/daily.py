from ledger.db.session import connect


def daily_totals(day):
    conn = connect()
    return conn.execute(
        "select account, sum(amount) from entries where day = ? group by account order by account",
        (day,)).fetchall()
