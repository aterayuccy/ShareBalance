"""Create a private, consistent snapshot of an existing Share Balance database."""
import argparse
from contextlib import closing
from datetime import datetime, timezone
import os
from pathlib import Path
import sqlite3
import tempfile


def backup(source, directory):
    source = source.resolve(strict=True)
    directory.mkdir(parents=True, mode=0o700, exist_ok=True)
    stamp = datetime.now(timezone.utc).strftime("%Y%m%dT%H%M%SZ")
    fd, filename = tempfile.mkstemp(prefix=f"accounts-{stamp}-", suffix=".sqlite", dir=directory)
    os.close(fd)
    path = Path(filename)
    try:
        with closing(sqlite3.connect(source.as_uri() + "?mode=ro", uri=True)) as original:
            with closing(sqlite3.connect(path)) as snapshot:
                original.backup(snapshot)
                if snapshot.execute("PRAGMA quick_check").fetchall() != [("ok",)]:
                    raise ValueError("SQLite integrity check failed")
                if snapshot.execute("PRAGMA foreign_key_check").fetchone():
                    raise ValueError("Invalid foreign key in snapshot")
                accounts = snapshot.execute("SELECT count(*) FROM accounts").fetchone()[0]
                portfolios = snapshot.execute("SELECT count(*) FROM portfolios").fetchone()[0]
        print(f"{path} ({accounts} accounts, {portfolios} portfolios)")
    except BaseException:
        path.unlink(missing_ok=True)
        raise


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("source", type=Path)
    parser.add_argument("backup_directory", type=Path)
    args = parser.parse_args()
    backup(args.source, args.backup_directory)
