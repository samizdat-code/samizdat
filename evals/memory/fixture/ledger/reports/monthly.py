from ledger.db.session import connect


def monthly_totals(month):
    conn = connect()
    cur = conn.execute(
        "select account, sum(amount) from entries where month = ? group by account order by account",
        (month,))
    return cur.fetchall()
