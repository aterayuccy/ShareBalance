# Share Balance

[Live app](https://sharebalance.alwaysdata.net/) · [GitHub repository](https://github.com/aterayuccy/ShareBalance)

Calculate how many shares to buy or sell to reach your desired allocation. Add stocks, enter the shares you hold and give each stock a desired weight. Weights must add up to 100%. Enter a positive cash amount for a deposit, a negative amount for a withdrawal or zero to rebalance your existing holdings.

Choose TWD or USD to value the portfolio. Each row shows the stock price in its quoted currency and the exchange rate into the selected currency. Refresh prices and exchange rates together. Trade estimates allow fractional shares and exclude fees and taxes.

Guests can use the full calculator. Sign in to save multiple portfolios, including unfinished drafts, and load them on another device. Each portfolio can mix stocks and ETFs across supported markets and stores its own holdings, desired weights, currency and cash flow. In **My portfolios**, select a portfolio to load it and refresh its quotes, or use **+** to start a new one. Names are optional. Unnamed portfolios appear under the local date and time of their last save. You can rename a portfolio, save a copy, or delete it.

Usernames must be unique. Passwords use at least 12 letters and digits combined, including at least one of each. Account management supports changing the username or password and deleting the account with its saved portfolios.

The Angular interface defaults to English and light mode. The top-right menu offers Traditional Chinese and a dark theme. These preferences are saved in the browser.

## Java backend

Spring Boot 3 and Java 21 serve the Angular app and its same-origin APIs. `/api/quote` fetches stock, ETF and exchange-rate quotes. `/api/account` manages sessions, accounts and portfolios. Previous clients can still call the Java handlers at their original URLs. DynamoDB stores accounts, unique username reservations, portfolio snapshots and sign-in attempt counters. Browser sessions expire on a server restart. `/api/health` checks the web process and `/api/ready` checks the DynamoDB table.

## Run locally

Run `docker compose up --build` and open [Share Balance on localhost](http://localhost:1010). Compose starts Java and DynamoDB Local, exposes them only on loopback and keeps the table in the `dynamodb-data` volume. Local mode uses dummy credentials.

For development without Docker, install Java 21, Node.js 22.12+ or 24, and start [DynamoDB Local](https://docs.aws.amazon.com/amazondynamodb/latest/developerguide/DynamoDBLocal.DownloadingAndRunning.html) on port 8000. From the project root on Windows:

```powershell
$env:DYNAMODB_LOCAL_ENDPOINT = 'http://127.0.0.1:8000'
./server/start.ps1
```

In another terminal run `npm ci` and `npm run dev` in `client`, then open [the Angular development server](http://localhost:5173). Its API requests are forwarded to Spring Boot on port 1010.

## Build and verify

From the repository root, with Java 21 selected and the local emulator running:

```powershell
npm --prefix client ci
npm --prefix client test
$env:DYNAMODB_LOCAL_ENDPOINT = 'http://127.0.0.1:8000'
./alwaysdata/build.ps1
node --test server/tests/accounts.test.mjs
```

The build produces `server/target/demo-0.0.1-SNAPSHOT.jar` with Angular bundled inside. The Node HTTP tests launch this JAR with isolated local tables and exercise both new accounts and imported portfolios. They need Node 22+, Python 3 with boto3, and access to the loopback emulator. Set `PYTHON_BIN` when the Python executable is not on PATH. Run the JAR directly with `java -jar server/target/demo-0.0.1-SNAPSHOT.jar`.

## Deploy and migrate existing accounts

1. Set up an AWS region and a dedicated DynamoDB table with string keys `pk` and `sk`. The supplied [CloudFormation template](deploy/dynamodb.yaml) starts at five provisioned read and write units and enables TTL for login-attempt records. Review pricing for the target account before creating the stack. The application creates its own table only in local-emulator mode.
2. Give the runtime AWS identity table-scoped `DescribeTable`, `GetItem`, `Query`, `PutItem`, `UpdateItem`, `DeleteItem` and `ConditionCheckItem` permissions. Specify `AWS_REGION`, `DYNAMODB_TABLE` and credentials through the host's private AWS configuration. Leave `DYNAMODB_LOCAL_ENDPOINT` unset. Set `SERVER_SERVLET_SESSION_COOKIE_SECURE=true` for the HTTPS site.
3. For the existing alwaysdata release, stop writes for the final SQLite backup, then follow the [account and portfolio migration procedure](server/tools/migrate-sqlite.md). Complete its verification before routing users to Java. Existing passwords are retained and users sign in again after cutover.
4. Build off-host and upload the JAR outside the public document root. Under **Web → Sites**, use **User program** with Java 21 and the command `java -jar /path/to/sharebalance.jar --server.address=:: --server.port=$PORT`. Check the site's actual memory use under load and confirm `/api/ready`, an existing login and a saved portfolio before reopening writes. [alwaysdata Java deployment guide](https://help.alwaysdata.com/en/docs/web-hosting/languages/java/configuration/)
