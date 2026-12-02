# Share Balance

[Live app](https://sharebalance.alwaysdata.net/) · [GitHub repository](https://github.com/aterayuccy/ShareBalance)

Calculate how many shares to buy or sell to reach your desired allocation. Add stocks, enter the shares you hold and give each stock a desired weight. Weights must add up to 100%. Enter a positive cash amount for a deposit, a negative amount for a withdrawal or zero to rebalance your existing holdings.

Choose TWD or USD to value the portfolio. Each row shows the stock price in its quoted currency and the exchange rate into the selected currency. Refresh prices and exchange rates together. Trade estimates allow fractional shares and exclude fees and taxes.

Guests can use the full calculator. Sign in to save multiple portfolios, including unfinished drafts, and load them on another device. Each portfolio can mix stocks and ETFs across supported markets and stores its own holdings, desired weights, currency and cash flow. In **My portfolios**, select a portfolio to load it and refresh its quotes, or use **+** to start a new one. Names are optional. Unnamed portfolios appear under the local date and time of their last save. You can rename a portfolio, save a copy, or delete it.

Usernames must be unique. Passwords use at least 12 letters and digits combined, including at least one of each. Account management supports changing the username or password and deleting the account with its saved portfolios.

The Angular interface defaults to English and light mode. The top-right menu offers Traditional Chinese and a dark theme. These preferences are saved in the browser.

## Local development

Use Node.js 22.12+ in the 22.x line or Node.js 24, and PHP 8.1+ with cURL and PDO SQLite. From the repository root, start the PHP API in PowerShell.

```powershell
$env:SHAREBALANCE_DATA_DIR = Join-Path $PWD '.runtime/accounts'
php -S 127.0.0.1:1010 -t alwaysdata/root
```

Start the Angular development server in a second terminal.

```powershell
cd client
npm ci
npm run dev
```

Open [localhost on port 5173](http://localhost:5173). The development server forwards API requests to port 1010.

## Verification

```powershell
cd client
npm test
npm run build
cd ..
node --test alwaysdata/tests/accounts.test.mjs
```

The account integration test launches PHP with a disposable database. Set `PHP_BIN` to the PHP executable if necessary. The legacy Spring API tests can also be run with Java 21 and the Maven wrapper in `server`.

## Deployment

On Windows, run `./alwaysdata/build.ps1` to build the Angular app into `alwaysdata/root`. The alwaysdata document root is `/home/sharebalance/portfolioallocator/alwaysdata/root`. PHP serves quotes and accounts. The SQLite database and session files live outside the document root and checkout, by default in `/home/sharebalance/.sharebalance-data`. Include this directory in private backups. Set `SHAREBALANCE_DATA_DIR` to override it.

After pushing the build, enable the existing update task in the `sharebalance` alwaysdata account for one run. It runs `git -C /home/sharebalance/portfolioallocator pull --ff-only origin main`. Confirm the site serves the new build and pause the task again.

For a container deployment, run `docker compose up --build` and open [localhost on port 1010](http://localhost:1010). The named volume holds the account database and sessions. The container also serves the legacy Spring stock and health endpoints. When deploying this image on Railway, mount a persistent volume at `/var/lib/sharebalance` for account storage.
