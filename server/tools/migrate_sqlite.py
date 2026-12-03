"""Import the private Share Balance SQLite database into a dedicated DynamoDB table."""
import argparse
from contextlib import closing
import json
from pathlib import Path
import sqlite3
import sys


class MigrationError(Exception):
    pass


ASCII_LOWER = str.maketrans("ABCDEFGHIJKLMNOPQRSTUVWXYZ", "abcdefghijklmnopqrstuvwxyz")


def source_items(path):
    items = {}
    owners = set()
    max_ids = {"accounts": 0, "portfolios": 0}

    def add(pk, sk, **values):
        if (pk, sk) in items:
            raise MigrationError("The source contains conflicting identifiers.")
        items[pk, sk] = dict(pk=pk, sk=sk, **values)

    uri = Path(path).resolve(strict=True).as_uri() + "?mode=ro"
    with closing(sqlite3.connect(uri, uri=True)) as db:
        db.row_factory = sqlite3.Row
        db.execute("BEGIN")  # All reads, including sequence high-water marks, share one snapshot.
        if db.execute("PRAGMA quick_check").fetchone()[0] != "ok" or db.execute("PRAGMA foreign_key_check").fetchone():
            raise MigrationError("SQLite integrity checks failed.")
        for row in db.execute("SELECT id, username, password_hash, session_version FROM accounts"):
            owner = row["id"]
            owners.add(owner)
            max_ids["accounts"] = max(max_ids["accounts"], owner)
            add(f"ACC#{owner}", "PROFILE", id=owner, username=row["username"],
                passwordHash=row["password_hash"], version=row["session_version"])
            add("USER#" + row["username"].translate(ASCII_LOWER), "OWNER", id=owner)

        columns = {row["name"] for row in db.execute("PRAGMA table_info(portfolios)")}
        if columns == {"account_id", "snapshot"}:
            # Before multi-portfolio support, the owner's ID was the only portfolio key.
            portfolio_query = """SELECT account_id, account_id AS id, '' AS name, snapshot,
                                 NULL AS saved_at, 1 AS legacy_slot FROM portfolios"""
        else:
            portfolio_query = "SELECT account_id, id, name, snapshot, saved_at, legacy_slot FROM portfolios"
        portfolio_count = 0
        for row in db.execute(portfolio_query):
            owner, portfolio_id = row["account_id"], row["id"]
            if owner not in owners:
                raise MigrationError("A portfolio has no owning account.")
            draft = json.loads(row["snapshot"])
            if not isinstance(draft, dict) or not isinstance(draft.get("rows"), list):
                raise MigrationError("The source contains an unreadable portfolio.")
            max_ids["portfolios"] = max(max_ids["portfolios"], portfolio_id)
            values = dict(id=portfolio_id, name=row["name"], snapshot=row["snapshot"])
            if row["saved_at"] is not None:
                values["savedAt"] = row["saved_at"]
            if row["legacy_slot"] == 1:
                values["legacy"] = True
                add(f"ACC#{owner}", "LEGACY", id=portfolio_id)
            add(f"ACC#{owner}", f"PORT#{portfolio_id}", **values)
            portfolio_count += 1
        for row in db.execute("SELECT name, seq FROM sqlite_sequence WHERE name IN ('accounts','portfolios')"):
            max_ids[row["name"]] = max(max_ids[row["name"]], row["seq"])
        add("SYS", "ACCOUNT_ID", seq=max_ids["accounts"])
        add("SYS", "PORTFOLIO_ID", seq=max_ids["portfolios"])
    return items, len(owners), portfolio_count


def missing_items(table, expected):
    missing = set(expected)
    options = {"ConsistentRead": True}
    while True:
        page = table.scan(**options)
        for item in page["Items"]:
            key = (item.get("pk"), item.get("sk"))
            if key not in expected or item != expected[key]:
                raise MigrationError("The destination contains unexpected or differing data. Import stopped.")
            missing.discard(key)
        if not page.get("LastEvaluatedKey"):
            return missing
        options["ExclusiveStartKey"] = page["LastEvaluatedKey"]


def migrate(table, expected, apply):
    missing = missing_items(table, expected)
    if apply and missing:
        for key in sorted(missing):
            # Import can resume after interruption; never overwrite an existing item.
            table.put_item(Item=expected[key], ConditionExpression="attribute_not_exists(pk)")
        missing = missing_items(table, expected)
    if missing:
        raise MigrationError(f"Verification failed: {len(missing)} expected records are missing.")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("database", help="private SQLite database or consistent backup")
    mode = parser.add_mutually_exclusive_group()
    mode.add_argument("--apply", action="store_true", help="import missing records, then verify")
    mode.add_argument("--verify", action="store_true", help="compare all records without writing")
    parser.add_argument("--table", help="existing dedicated table with String keys pk and sk")
    parser.add_argument("--region", help="AWS region of the destination")
    parser.add_argument("--endpoint-url", help="DynamoDB Local URL, for local rehearsal")
    args = parser.parse_args()
    online = args.apply or args.verify
    if online and not (args.table and args.region):
        parser.error("--apply and --verify require an explicit --table and --region")
    try:
        expected, accounts, portfolios = source_items(args.database)
        print(f"Source: {accounts} accounts, {portfolios} portfolios, {len(expected)} DynamoDB items.")
        if not online:
            print("Dry run complete. No DynamoDB connection was opened.")
            return 0
        import boto3
        from botocore.exceptions import BotoCoreError, ClientError
        try:
            table = boto3.resource("dynamodb", region_name=args.region, endpoint_url=args.endpoint_url).Table(args.table)
            keys = {key["KeyType"]: key["AttributeName"] for key in table.key_schema}
            attr_types = {attr["AttributeName"]: attr["AttributeType"] for attr in table.attribute_definitions}
            if keys != {"HASH": "pk", "RANGE": "sk"} or any(attr_types.get(name) != "S" for name in ("pk", "sk")):
                raise MigrationError("Destination must use String partition key pk and String sort key sk.")
            migrate(table, expected, args.apply)
        except ClientError as exc:
            raise MigrationError("DynamoDB request failed: " + exc.response["Error"]["Code"]) from None
        except BotoCoreError as exc:
            raise MigrationError("AWS connection or credentials error: " + type(exc).__name__) from None
        print("Verified all imported records, owner links and sequence values.")
        return 0
    except MigrationError as exc:
        print(str(exc), file=sys.stderr)
    except ModuleNotFoundError:
        print("Install boto3 to connect to DynamoDB.", file=sys.stderr)
    except (OSError, sqlite3.Error, ValueError, TypeError, KeyError) as exc:
        print("Could not read the expected SQLite data: " + type(exc).__name__, file=sys.stderr)
    return 1


if __name__ == "__main__":
    sys.exit(main())
