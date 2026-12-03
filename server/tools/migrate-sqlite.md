# Move the existing accounts and portfolios to DynamoDB

The one-time importer reads both Share Balance SQLite formats. It preserves usernames, existing password hashes, account and portfolio IDs, saved names, UTC timestamps, editable draft contents and the old single-portfolio slot. It also reserves previously issued IDs for deleted records. Users sign in again after the switch to Java.

1. Prepare an empty DynamoDB table in the application's AWS account and region, with String partition key `pk` and String sort key `sk`. Give the migration identity `DescribeTable`, `Scan` and `PutItem` on this table. Use a private host with Python 3 and install the AWS SDK there with `python3 -m pip install boto3` in a virtual environment.
2. Stop writes to the SQLite-backed site before the final copy. Use SQLite's backup facility to make a consistent backup of `accounts.sqlite` (default source directory on alwaysdata is `~/.sharebalance-data`). Keep this file outside the repository and the web root. Keep both applications from writing until verification completes.
3. Run the commands below from the checkout, specifying the region and table used by the Java service. The first command reads only the source. Apply verifies every destination record before writing missing items, then compares the full destination with the source. Verify can also run separately.

   ```sh
   python3 server/tools/migrate_sqlite.py /private/path/accounts.sqlite
   python3 server/tools/migrate_sqlite.py /private/path/accounts.sqlite --table "$DYNAMODB_TABLE" --region "$AWS_REGION" --apply
   python3 server/tools/migrate_sqlite.py /private/path/accounts.sqlite --table "$DYNAMODB_TABLE" --region "$AWS_REGION" --verify
   ```

4. If the import is interrupted, leave the site in maintenance mode and repeat apply using the same snapshot and destination. The tool can resume from a partial import. It stops on a conflicting or unrelated row and never overwrites an existing entry. If verification fails, keep serving from the original SQLite database until the discrepancy is resolved, and take a fresh final snapshot if the original accepts more changes. After verification, switch traffic to Java and check an existing login and its saved portfolios. Keep the private backup through the rollout. Reconcile any new DynamoDB writes before a later rollback to SQLite.

For an offline rehearsal, use synthetic source data, DynamoDB Local and disposable AWS credentials. Add `--endpoint-url http://127.0.0.1:8000` to the apply and verify commands. Dry runs work without boto3. The importer prints counts and does not write export files.
