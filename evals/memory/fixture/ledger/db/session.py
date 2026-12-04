import os
import sqlite3

DB = os.environ.get("LEDGER_DB", "/tmp/ledger.sqlite")


def connect(path=None):
    return sqlite3.connect(path or DB)
