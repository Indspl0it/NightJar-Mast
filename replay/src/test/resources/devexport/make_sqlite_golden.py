"""Writes sqlite-golden.sqlite, the real SQLite file of the PC SQLite reader test.

Run from this folder: python -I make_sqlite_golden.py
The values follow fixed formulas; SqliteFileTest computes the same formulas and compares.
A small page size (1024) gives a b-tree with interior pages and a row with overflow pages.
"""

import os
import sqlite3
import sys

KNOWN = [
    0, 1, -1, 127, -128, 32767, -32768, 8388607, -8388608, 2147483647, -2147483648,
    140737488355327, 9223372036854775807, -9223372036854775808,
]
ROWS = 2000
OVERFLOW_ROW = 1000
OVERFLOW_BYTES = 5000


def n(i):
    return KNOWN[i % len(KNOWN)] if i % 2 == 0 else -31 * i * i


def t(i):
    return "पंक्ति 7" if i == 7 else "row-%d" % i


def b(i):
    size = OVERFLOW_BYTES if i == OVERFLOW_ROW else i % 50
    return bytes(((i * j) & 0xFF) for j in range(size))


def main():
    here = os.path.dirname(os.path.abspath(__file__))
    target = os.path.join(here, "sqlite-golden.sqlite")
    if os.path.exists(target):
        sys.exit("sqlite-golden.sqlite exists; move it away first.")
    db = sqlite3.connect(target)
    db.execute("PRAGMA page_size = 1024")
    db.execute("PRAGMA journal_mode = DELETE")
    db.execute(
        "CREATE TABLE `value_rows` (`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, "
        "`n` INTEGER, `f` REAL, `t` TEXT, `b` BLOB, `z` INTEGER, `d` INTEGER NOT NULL DEFAULT (0))"
    )
    db.execute("CREATE TABLE `table_key` (`k` INTEGER NOT NULL, `v` TEXT, PRIMARY KEY(`k`))")
    for i in range(1, ROWS + 1):
        db.execute(
            "INSERT INTO `value_rows` (`id`, `n`, `f`, `t`, `b`, `z`, `d`) VALUES (?, ?, ?, ?, ?, NULL, ?)",
            (i, n(i), i / 8.0, t(i), b(i), i % 2),
        )
    for k in (10, 20, 30):
        db.execute("INSERT INTO `table_key` (`k`, `v`) VALUES (?, ?)", (k, "v%d" % k))
    db.commit()
    db.execute("VACUUM")
    db.close()


if __name__ == "__main__":
    main()
