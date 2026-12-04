import os
from pathlib import Path
import sqlite3
import subprocess
import sys
import tempfile
import unittest
from uuid import uuid4
from urllib.parse import urlsplit, urlunsplit

from migrate_sqlite import MigrationError, migrate, source_documents


DRAFT = '{"rows":[{"symbol":"VOO","quantity":"2","weight":"100"}],"cashFlow":"-75","baseCurrency":"USD"}'


class MigrationTests(unittest.TestCase):
    def fixture(self, legacy=False):
        directory = tempfile.TemporaryDirectory()
        self.addCleanup(directory.cleanup)
        path = Path(directory.name) / "accounts.sqlite"
        db = sqlite3.connect(path)
        try:
            db.executescript("""
                CREATE TABLE accounts (id INTEGER PRIMARY KEY AUTOINCREMENT,
                    username TEXT UNIQUE COLLATE NOCASE, password_hash TEXT, session_version INTEGER);
                INSERT INTO accounts VALUES (11,'ÄLEX','synthetic-hash',3), (18,'temp','unused',1);
                DELETE FROM accounts WHERE id=18;
            """)
            if legacy:
                db.execute("CREATE TABLE portfolios (account_id INTEGER PRIMARY KEY, snapshot TEXT)")
                db.execute("INSERT INTO portfolios VALUES (11,?)", [DRAFT])
            else:
                db.executescript("""
                    CREATE TABLE portfolios (id INTEGER PRIMARY KEY AUTOINCREMENT, account_id INTEGER,
                        name TEXT, snapshot TEXT, saved_at TEXT, legacy_slot INTEGER);
                    INSERT INTO portfolios VALUES (44,11,'temporary','{}',NULL,NULL);
                    DELETE FROM portfolios WHERE id=44;
                """)
                db.execute("INSERT INTO portfolios VALUES (12,11,'',?,NULL,1)", [DRAFT])
                db.execute("INSERT INTO portfolios VALUES (13,11,'我的組合',?,'2026-12-02T12:30:00.100Z',NULL)", [DRAFT])
            db.commit()
        finally:
            db.close()
        return path

    def test_snapshot_preserves_owner_legacy_slot_and_high_water_ids(self):
        data = source_documents(self.fixture())
        self.assertEqual(len(data["accounts"]), 1)
        self.assertEqual(len(data["portfolios"]), 2)
        self.assertEqual(data["counters"]["ACCOUNT_ID"]["seq"], 18)
        self.assertEqual(data["counters"]["PORTFOLIO_ID"]["seq"], 44)
        self.assertEqual(data["accounts"][11]["usernameKey"], "Älex")
        self.assertEqual(data["accounts"][11]["version"], 3)
        self.assertEqual(data["accounts"][11]["passwordHash"], "synthetic-hash")
        self.assertIsNone(data["portfolios"][12]["savedAt"])
        self.assertTrue(data["portfolios"][12]["legacy"])
        self.assertEqual(data["portfolios"][12]["ownerId"], 11)
        self.assertEqual(data["portfolios"][13]["name"], "我的組合")
        self.assertEqual(data["portfolios"][13]["snapshot"]["rows"][0]["symbol"], "VOO")
        self.assertEqual(data["portfolios"][13]["snapshot"]["cashFlow"], "-75")
        self.assertEqual(data["portfolios"][13]["savedAt"], "2026-12-02T12:30:00.100Z")

    def test_single_slot_schema(self):
        data = source_documents(self.fixture(legacy=True))
        self.assertEqual(len(data["accounts"]), 1)
        self.assertEqual(len(data["portfolios"]), 1)
        self.assertTrue(data["portfolios"][11]["legacy"])
        self.assertEqual(data["portfolios"][11]["ownerId"], 11)
        self.assertEqual(data["counters"]["PORTFOLIO_ID"]["seq"], 11)

    @unittest.skipUnless(os.getenv("MONGODB_TEST_URI"), "optional local MongoDB integration")
    def test_mongo_resumes_and_rejects_conflicting_destinations(self):
        from bson.int64 import Int64
        from pymongo import MongoClient
        from migrate_sqlite import mongo_documents

        uri = urlsplit(os.environ["MONGODB_TEST_URI"])
        self.assertEqual(uri.scheme, "mongodb")
        self.assertIn(uri.hostname, ("127.0.0.1", "localhost", "::1"))
        self.assertNotIn(",", uri.netloc)
        name = "migration_test_" + uuid4().hex
        test_uri = urlunsplit((uri.scheme, uri.netloc, "/" + name, uri.query, ""))
        client = MongoClient(test_uri, serverSelectionTimeoutMS=5000)
        self.addCleanup(client.close)
        self.addCleanup(client.drop_database, name)
        db = client[name]
        source = self.fixture()
        data = source_documents(source)
        db.accounts.insert_one(mongo_documents(data)["accounts"][11])  # Previous attempt stopped here.
        env = {**os.environ, "MONGODB_URI": test_uri}
        command = [sys.executable, "-B", str(Path(__file__).with_name("migrate_sqlite.py")), str(source)]
        dry = subprocess.run(command, env=env, capture_output=True, text=True, check=True)
        self.assertIn("Dry run complete", dry.stdout)
        self.assertEqual(db.portfolios.count_documents({}), 0)
        subprocess.run([*command, "--apply"], env=env, capture_output=True, text=True, check=True)
        subprocess.run([*command, "--verify"], env=env, capture_output=True, text=True, check=True)
        migrate(db, data, apply=True)
        migrate(db, data, apply=False)
        self.assertIsInstance(db.portfolios.find_one({"_id": 12})["ownerId"], Int64)
        db.counters.update_one({"_id": "ACCOUNT_ID"}, {"$set": {"seq": Int64(55)}})
        with self.assertRaises(MigrationError):
            migrate(db, data, apply=True)
        self.assertEqual(db.counters.find_one({"_id": "ACCOUNT_ID"})["seq"], 55)


if __name__ == "__main__":
    unittest.main()
