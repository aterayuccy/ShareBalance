import os
from pathlib import Path
import sqlite3
import subprocess
import sys
import tempfile
import unittest
from uuid import uuid4

from migrate_sqlite import MigrationError, migrate, source_items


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
        data, accounts, portfolios = source_items(self.fixture())
        self.assertEqual((accounts, portfolios), (1, 2))
        self.assertEqual(data["SYS", "ACCOUNT_ID"]["seq"], 18)
        self.assertEqual(data["SYS", "PORTFOLIO_ID"]["seq"], 44)
        self.assertEqual(data["USER#Älex", "OWNER"]["id"], 11)
        self.assertEqual(data["ACC#11", "PROFILE"]["version"], 3)
        self.assertEqual(data["ACC#11", "PROFILE"]["passwordHash"], "synthetic-hash")
        self.assertNotIn("savedAt", data["ACC#11", "PORT#12"])
        self.assertTrue(data["ACC#11", "PORT#12"]["legacy"])
        self.assertEqual(data["ACC#11", "LEGACY"]["id"], 12)
        self.assertEqual(data["ACC#11", "PORT#13"]["name"], "我的組合")
        self.assertEqual(data["ACC#11", "PORT#13"]["snapshot"], DRAFT)
        self.assertEqual(data["ACC#11", "PORT#13"]["savedAt"], "2026-12-02T12:30:00.100Z")

    def test_single_slot_schema(self):
        data, accounts, portfolios = source_items(self.fixture(legacy=True))
        self.assertEqual((accounts, portfolios), (1, 1))
        self.assertEqual(data["ACC#11", "LEGACY"]["id"], 11)
        self.assertEqual(data["SYS", "PORTFOLIO_ID"]["seq"], 11)

    @unittest.skipUnless(os.getenv("DYNAMODB_LOCAL_PORT"), "optional DynamoDB Local integration")
    def test_real_dynamo_local_resumes_and_rejects_conflicting_destinations(self):
        import boto3
        from migrate_sqlite import missing_items
        dynamo = boto3.resource("dynamodb", region_name="us-west-2",
                                endpoint_url=f"http://127.0.0.1:{int(os.environ['DYNAMODB_LOCAL_PORT'])}",
                                aws_access_key_id="localtest", aws_secret_access_key="localtest")
        table = dynamo.create_table(TableName="MigrationTest" + uuid4().hex, BillingMode="PAY_PER_REQUEST",
                                    KeySchema=[{"AttributeName": "pk", "KeyType": "HASH"},
                                               {"AttributeName": "sk", "KeyType": "RANGE"}],
                                    AttributeDefinitions=[{"AttributeName": n, "AttributeType": "S"} for n in ("pk", "sk")])
        self.addCleanup(table.delete)
        table.wait_until_exists()
        source = self.fixture()
        data, _, _ = source_items(source)
        table.put_item(Item=data["ACC#11", "PROFILE"])  # previous attempt stopped here
        self.assertEqual(len(missing_items(table, data)), len(data) - 1)
        env = {**os.environ, "AWS_ACCESS_KEY_ID": "localtest", "AWS_SECRET_ACCESS_KEY": "localtest"}
        command = [sys.executable, "-B", str(Path(__file__).with_name("migrate_sqlite.py")), str(source),
                   "--table", table.name, "--region", "us-west-2",
                   "--endpoint-url", f"http://127.0.0.1:{int(os.environ['DYNAMODB_LOCAL_PORT'])}"]
        dry = subprocess.run(command, env=env, capture_output=True, text=True, check=True)
        self.assertIn("Dry run complete", dry.stdout)
        self.assertEqual(len(missing_items(table, data)), len(data) - 1)
        subprocess.run([*command, "--apply"], env=env, capture_output=True, text=True, check=True)
        subprocess.run([*command, "--verify"], env=env, capture_output=True, text=True, check=True)
        migrate(table, data, apply=True)
        migrate(table, data, apply=False)
        table.put_item(Item=dict(pk="SYS", sk="ACCOUNT_ID", seq=55))
        with self.assertRaises(MigrationError):
            migrate(table, data, apply=True)
        existing = table.get_item(Key={"pk": "SYS", "sk": "ACCOUNT_ID"}, ConsistentRead=True)
        self.assertEqual(existing["Item"]["seq"], 55)


if __name__ == "__main__":
    unittest.main()
