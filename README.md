# Share Balance

[Live app](https://sharebalance.alwaysdata.net/) · [GitHub repository](https://github.com/aterayuccy/ShareBalance)

Calculate how many shares to buy or sell to reach your desired allocation. Add stocks, enter the shares you hold and give each stock a desired weight. Weights must add up to 100%. Enter a positive cash amount for a deposit, a negative amount for a withdrawal or zero to rebalance your existing holdings.

Choose TWD or USD to value the portfolio. Each row shows the stock price in its quoted currency and the exchange rate into the selected currency. Refresh prices and exchange rates together. Trade estimates allow fractional shares and exclude fees and taxes.

Guests can use the full calculator. Sign in to save multiple portfolios, including unfinished drafts, and load them on another device. Each portfolio can mix stocks and ETFs across supported markets and stores its own holdings, desired weights, currency and cash flow. In **My portfolios**, select a portfolio to load it and refresh its quotes, or use **+** to start a new one. Names are optional. Unnamed portfolios appear under the local date and time of their last save. You can rename a portfolio, save a copy, or delete it.

Usernames must be unique. Passwords use at least 12 letters and digits combined, including at least one of each. Account management supports changing the username or password and deleting the account with its saved portfolios.

The Angular interface defaults to English and light mode. The top-right menu offers Traditional Chinese and a dark theme. These preferences are saved in the browser.

## Java backend

Spring Boot 3 and Java 21 serve the Angular app and its same-origin APIs. `/api/quote` fetches stock, ETF and exchange-rate quotes. `/api/account` manages sessions, accounts and portfolios. Previous clients can still call the Java handlers at their original URLs. MongoDB stores accounts, saved portfolios and login attempt counters. Browser sessions expire on a server restart. `/api/health` checks the web process and `/api/ready` checks database readiness.

## Run locally

Run `docker compose up --build` and open [Share Balance on localhost](http://localhost:1010). Compose starts Java and a single-node MongoDB replica set. Both ports bind to loopback. The `mongo-data` volume keeps your data across restarts.

For frontend and backend development, run `docker compose up -d --wait mongo` or use an existing MongoDB replica set. Install Java 21 and Node.js 22.12+ or 24. From the project root on Windows, start the backend:

```powershell
$env:MONGODB_URI = 'mongodb://127.0.0.1:27017/sharebalance?replicaSet=rs0&directConnection=true'
./server/start.ps1
```

In another terminal run `npm ci` and `npm run dev` in `client`, then open [the Angular development server](http://localhost:5173). Its API requests go to Spring Boot on port 1010.

## Build and verify

With Java 21, Python 3 with PyMongo 4 and the local replica set running, use the following commands from the repository root. The database integration tests use disposable test databases. Set `PYTHON_BIN` if the HTTP tests need a specific Python executable.

```powershell
$env:MONGODB_TEST_URI = 'mongodb://127.0.0.1:27017/sharebalance_test?replicaSet=rs0&directConnection=true'
npm --prefix client ci
npm --prefix client test
./alwaysdata/build.ps1
node --test server/tests/accounts.test.mjs
python -m unittest discover -s server/tools -p 'test_*.py'
```

The build produces `server/target/demo-0.0.1-SNAPSHOT.jar` with Angular bundled inside. Run it with `java -jar server/target/demo-0.0.1-SNAPSHOT.jar` and the same `MONGODB_URI` as above.

## Deploy and migrate existing accounts

1. Use a dedicated database on a MongoDB replica set (such as MongoDB Atlas). Configure `MONGODB_URI` in the hosting account's private environment with the database name in the URI and an identity with `readWrite` on that database. With Atlas, allow the Java host's outgoing IP and use the cluster's TLS connection string. The backend uses transactions for changes spanning accounts and portfolios.
2. Stop writes to the existing SQLite-backed site and make a consistent backup. Follow the [SQLite import and verification procedure](server/tools/migrate-sqlite.md) before serving the MongoDB-backed application. Existing passwords and portfolio ownership are preserved. Users sign in again after the switch.
3. Build off-host and upload the JAR outside the public document root. Under **Web → Sites**, choose **User program** with Java 21 and the command `java -jar /path/to/sharebalance.jar --server.address=:: --server.port=$PORT`. Set `SERVER_SERVLET_SESSION_COOKIE_SECURE=true`. Verify `/api/ready`, an existing login and a saved portfolio before reopening writes. [alwaysdata Java deployment guide](https://help.alwaysdata.com/en/docs/web-hosting/languages/java/configuration/)
