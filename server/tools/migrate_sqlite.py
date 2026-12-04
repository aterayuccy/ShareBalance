"""Import the private Share Balance SQLite database into a dedicated MongoDB database."""
import argparse
from contextlib import closing
import json
import os
from pathlib import Path
import sqlite3
import sys


class MigrationError(Exception):
    pass


ASCII_LOWER = str.maketrans("ABCDEFGHIJKLMNOPQRSTUVWXYZ", "abcdefghijklmnopqrstuvwxyz")
LONG_FIELDS = {"accounts": ("_id", "version"), "portfolios": ("_id", "ownerId"), "counters": ("seq",)}


def source_documents(path):
    documents = {name: {} for name in LONG_FIELDS}
    usernames = set()
    legacy_owners = set()
    max_ids = {"accounts": 0, "portfolios": 0}

    def add(collection, document):
        records = documents[collection]
        if document["_id"] in records:
            raise MigrationError("The source contains conflicting identifiers.")
        records[document["_id"]] = document

    uri = Path(path).resolve(strict=True).as_uri() + "?mode=ro"
    with closing(sqlite3.connect(uri, uri=True)) as db:
        db.row_factory = sqlite3.Row
        db.execute("BEGIN")  # Include sequence high-water marks in the same read-only snapshot.
        if db.execute("PRAGMA quick_check").fetchone()[0] != "ok" or db.execute("PRAGMA foreign_key_check").fetchone():
            raise MigrationError("SQLite integrity checks failed.")
        for row in db.execute("SELECT id, username, password_hash, session_version FROM accounts"):
            owner = row["id"]
            username_key = row["username"].translate(ASCII_LOWER)
            if username_key in usernames:
                raise MigrationError("The source contains conflicting usernames.")
            usernames.add(username_key)
            max_ids["accounts"] = max(max_ids["accounts"], owner)
            add("accounts", dict(_id=owner, username=row["username"], usernameKey=username_key,
                                 passwordHash=row["password_hash"], version=row["session_version"]))

        columns = {row["name"] for row in db.execute("PRAGMA table_info(portfolios)")}
        if columns == {"account_id", "snapshot"}:
            portfolio_query = """SELECT account_id, account_id AS id, '' AS name, snapshot,
                                 NULL AS saved_at, 1 AS legacy_slot FROM portfolios"""
        else:
            portfolio_query = "SELECT account_id, id, name, snapshot, saved_at, legacy_slot FROM portfolios"
        for row in db.execute(portfolio_query):
            owner, portfolio_id = row["account_id"], row["id"]
            if owner not in documents["accounts"]:
                raise MigrationError("A portfolio has no owning account.")
            draft = json.loads(row["snapshot"])
            if not isinstance(draft, dict) or not isinstance(draft.get("rows"), list):
                raise MigrationError("The source contains an unreadable portfolio.")
            max_ids["portfolios"] = max(max_ids["portfolios"], portfolio_id)
            values = dict(_id=portfolio_id, ownerId=owner, name=row["name"], snapshot=draft, savedAt=row["saved_at"])
            if row["legacy_slot"] == 1:
                if owner in legacy_owners:
                    raise MigrationError("An account has conflicting legacy portfolio slots.")
                legacy_owners.add(owner)
                values["legacy"] = True
            add("portfolios", values)
        for row in db.execute("SELECT name, seq FROM sqlite_sequence WHERE name IN ('accounts','portfolios')"):
            max_ids[row["name"]] = max(max_ids[row["name"]], row["seq"])
        add("counters", dict(_id="ACCOUNT_ID", seq=max_ids["accounts"]))
        add("counters", dict(_id="PORTFOLIO_ID", seq=max_ids["portfolios"]))
    return documents


def mongo_documents(source):
    from bson.int64 import Int64

    result = {}
    for collection, records in source.items():
        result[collection] = {}
        for key, document in records.items():
            converted = document.copy()
            for field in LONG_FIELDS[collection]:
                converted[field] = Int64(document[field])
            result[collection][key] = converted
    return result


def same_document(actual, expected):
    from bson.json_util import CANONICAL_JSON_OPTIONS, dumps

    if actual is None or expected is None:
        return False
    # Python equality treats True, 1 and 1.0 as equal. Java also distinguishes BSON int64 from int32.
    return (dumps(actual, json_options=CANONICAL_JSON_OPTIONS, sort_keys=True)
            == dumps(expected, json_options=CANONICAL_JSON_OPTIONS, sort_keys=True))


def missing_documents(db, expected):

    collections = set(db.list_collection_names())
    if collections - expected.keys() - {"attempts"}:
        raise MigrationError("The destination contains unrelated collections. Import stopped.")
    if "attempts" in collections and db["attempts"].find_one({}, {"_id": 1}):
        raise MigrationError("The destination already contains login activity. Import stopped.")
    missing = {name: set(records) for name, records in expected.items()}
    for collection in expected.keys() & collections:
        for document in db[collection].find():
            key = document["_id"]
            if not isinstance(key, (str, int)) or not same_document(document, expected[collection].get(key)):
                raise MigrationError("The destination contains unexpected or differing data. Import stopped.")
            missing[collection].discard(key)
    return missing


def migrate(db, source, apply):
    from pymongo.errors import DuplicateKeyError

    expected = mongo_documents(source)
    missing = missing_documents(db, expected)
    if apply and any(missing.values()):
        for collection, keys in missing.items():
            for key in sorted(keys):
                try:
                    db[collection].insert_one(expected[collection][key])
                except DuplicateKeyError:
                    # Another copy of the same import may have inserted this ID first.
                    if not same_document(db[collection].find_one({"_id": key}), expected[collection][key]):
                        raise MigrationError("A destination document conflicts with this import.") from None
        missing = missing_documents(db, expected)
    if any(missing.values()):
        count = sum(map(len, missing.values()))
        raise MigrationError(f"Verification failed: {count} expected records are missing.")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("database", help="private SQLite database or consistent backup")
    mode = parser.add_mutually_exclusive_group()
    mode.add_argument("--apply", action="store_true", help="import missing documents, then verify")
    mode.add_argument("--verify", action="store_true", help="compare all documents without writing")
    args = parser.parse_args()
    online = args.apply or args.verify
    uri = os.environ.get("MONGODB_URI")
    if online and not uri:
        parser.error("--apply and --verify require MONGODB_URI including the destination database")
    try:
        source = source_documents(args.database)
        print(f"Source: {len(source['accounts'])} accounts, {len(source['portfolios'])} portfolios.")
        if not online:
            print("Dry run complete. No MongoDB connection was opened.")
            return 0
        from pymongo import MongoClient, ReadPreference
        from pymongo.errors import PyMongoError
        from pymongo.write_concern import WriteConcern
        try:
            with MongoClient(uri, serverSelectionTimeoutMS=10000) as client:
                db = client.get_default_database(read_preference=ReadPreference.PRIMARY,
                                                 write_concern=WriteConcern("majority"))
                if db.name in {"admin", "config", "local"}:
                    raise MigrationError("Choose a dedicated application database in MONGODB_URI.")
                migrate(db, source, args.apply)
        except (PyMongoError, ValueError) as exc:
            # Connection and authentication errors may contain private URI details.
            raise MigrationError("MongoDB connection or operation failed: " + type(exc).__name__) from None
        print("Verified all imported documents, owner links and sequence values.")
        return 0
    except MigrationError as exc:
        print(str(exc), file=sys.stderr)
    except ModuleNotFoundError:
        print("Install pymongo to connect to MongoDB.", file=sys.stderr)
    except (OSError, sqlite3.Error, ValueError, TypeError, KeyError) as exc:
        print("Could not read the expected SQLite data: " + type(exc).__name__, file=sys.stderr)
    return 1


if __name__ == "__main__":
    sys.exit(main())
