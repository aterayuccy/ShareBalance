# Move existing accounts and portfolios to MongoDB

The importer reads both Share Balance SQLite formats. It preserves usernames, password hashes, account and portfolio IDs, optional names, timestamps and draft contents. It also preserves each user's original single-portfolio slot and the SQLite sequence values, including IDs issued to records that were later deleted.

1. Prepare a dedicated empty database on a MongoDB replica set. Set `MONGODB_URI` in your private environment to a connection string that includes the database name. Give the migration user `readWrite` on this database. In a Python 3 virtual environment, install the driver with `python3 -m pip install "pymongo>=4.10,<5"`.
2. Stop writes to the SQLite-backed site and use SQLite's backup facility to take a consistent copy of `accounts.sqlite`. The default alwaysdata source directory is `~/.sharebalance-data`. Keep this backup outside the repository and web root. Keep normal application writes paused through verification.
3. Run these commands against the same backup and destination:

   ```sh
   python3 server/tools/migrate_sqlite.py /private/path/accounts.sqlite
   python3 server/tools/migrate_sqlite.py /private/path/accounts.sqlite --apply
   python3 server/tools/migrate_sqlite.py /private/path/accounts.sqlite --verify
   ```

   The first command checks the source offline and prints counts. Apply checks existing destination documents, inserts missing documents and verifies the complete result. Verify runs that comparison without writing. A conflicting document stops the import.
4. If interrupted, rerun apply using the same backup and database. Once verification succeeds, configure the Java app with the destination URI, check its readiness endpoint, sign in with an existing account and open a saved portfolio. Keep the backup through cutover. Any later rollback to SQLite must account for new writes made by the Java app.
