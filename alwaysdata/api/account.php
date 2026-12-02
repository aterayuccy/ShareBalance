<?php
declare(strict_types=1);

header('Content-Type: application/json; charset=utf-8');
header('Cache-Control: no-store');
header('X-Content-Type-Options: nosniff');
ini_set('display_errors', '0');

function rejectRequest(int $status, string $code): never
{
    http_response_code($status);
    echo json_encode(['error' => $code]);
    exit;
}

function openDatabase(string $directory): PDO
{
    $db = new PDO('sqlite:' . $directory . '/accounts.sqlite', null, null, [
        PDO::ATTR_ERRMODE => PDO::ERRMODE_EXCEPTION,
        PDO::ATTR_DEFAULT_FETCH_MODE => PDO::FETCH_ASSOC,
    ]);
    $db->exec('PRAGMA busy_timeout = 5000');
    $db->exec('PRAGMA foreign_keys = ON');
    $db->exec('CREATE TABLE IF NOT EXISTS accounts (
        id INTEGER PRIMARY KEY AUTOINCREMENT,
        username TEXT NOT NULL COLLATE NOCASE UNIQUE,
        password_hash TEXT NOT NULL,
        session_version INTEGER NOT NULL DEFAULT 1
    )');
    migratePortfolios($db);
    $db->exec('CREATE TABLE IF NOT EXISTS attempts (
        bucket TEXT PRIMARY KEY,
        attempts INTEGER NOT NULL,
        expires INTEGER NOT NULL
    )');
    return $db;
}

function query(PDO $db, string $sql, array $args): PDOStatement
{
    $stmt = $db->prepare($sql);
    $stmt->execute($args);
    return $stmt;
}

function migratePortfolios(PDO $db): void
{
    if ((int)$db->query('PRAGMA user_version')->fetchColumn() >= 1) {
        return;
    }
    // Serialize the initial migration across concurrent requests, including on fresh installations.
    $db->exec('BEGIN IMMEDIATE');
    try {
        if ((int)$db->query('PRAGMA user_version')->fetchColumn() < 1) {
            $old = $db->query("SELECT 1 FROM sqlite_master WHERE type = 'table' AND name = 'portfolios'")->fetchColumn();
            if ($old) {
                $db->exec('ALTER TABLE portfolios RENAME TO portfolios_before_multi');
            }
            // Only the legacy client addresses a portfolio by account alone. NULL slots are independent.
            $db->exec("CREATE TABLE portfolios (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                account_id INTEGER NOT NULL REFERENCES accounts(id) ON DELETE CASCADE,
                name TEXT NOT NULL DEFAULT '',
                snapshot TEXT NOT NULL,
                saved_at TEXT,
                legacy_slot INTEGER CHECK (legacy_slot = 1),
                UNIQUE(account_id, legacy_slot)
            )");
            $db->exec('CREATE INDEX portfolios_recent ON portfolios(account_id, saved_at DESC, id DESC)');
            if ($old) {
                $db->exec('INSERT INTO portfolios(account_id, snapshot, legacy_slot)
                    SELECT account_id, snapshot, 1 FROM portfolios_before_multi');
                $db->exec('DROP TABLE portfolios_before_multi');
            }
            $db->exec('PRAGMA user_version = 1');
        }
        $db->exec('COMMIT');
    } catch (Throwable $error) {
        $db->exec('ROLLBACK');
        throw $error;
    }
}

function startPrivateSession(string $directory): void
{
    $local = in_array($_SERVER['SERVER_NAME'] ?? '', ['localhost', '127.0.0.1', '::1'], true);
    ini_set('session.use_strict_mode', '1');
    ini_set('session.use_only_cookies', '1');
    session_save_path($directory);
    session_name('sharebalance_session');
    session_set_cookie_params([
        'path' => '/api/',
        'secure' => !$local || (!empty($_SERVER['HTTPS']) && $_SERVER['HTTPS'] !== 'off'),
        'httponly' => true,
        'samesite' => 'Lax',
    ]);
    if (!session_start()) {
        throw new RuntimeException('Could not start session');
    }
    $_SESSION['csrf'] ??= bin2hex(random_bytes(32));
}

function replaceSession(?array $account): void
{
    if (!session_regenerate_id(true)) {
        throw new RuntimeException('Could not rotate session');
    }
    $_SESSION = ['csrf' => bin2hex(random_bytes(32))];
    if ($account !== null) {
        $_SESSION['id'] = (int)$account['id'];
        $_SESSION['version'] = (int)$account['session_version'];
    }
}

function sessionAccount(PDO $db): ?array
{
    if (!isset($_SESSION['id'], $_SESSION['version'])) {
        return null;
    }
    $account = query($db, 'SELECT * FROM accounts WHERE id = ? AND session_version = ?',
        [$_SESSION['id'], $_SESSION['version']])->fetch();
    if (!$account) {
        replaceSession(null);
        return null;
    }
    return $account;
}

function sessionView(?array $account): array
{
    return [
        'accountId' => $account === null ? null : (int)$account['id'],
        'username' => $account['username'] ?? null,
        'csrf' => $_SESSION['csrf'],
    ];
}

function verifySessionToken(): void
{
    $csrf = $_SERVER['HTTP_X_CSRF_TOKEN'] ?? '';
    if (!hash_equals($_SESSION['csrf'], $csrf)) {
        rejectRequest(403, 'csrf_invalid');
    }
}

function requestBody(): array
{
    verifySessionToken();
    if (strtolower(trim(explode(';', $_SERVER['CONTENT_TYPE'] ?? '')[0])) !== 'application/json') {
        rejectRequest(415, 'request_invalid');
    }
    $body = file_get_contents('php://input', false, null, 0, 65537);
    if ($body === false || strlen($body) > 65536) {
        rejectRequest(413, 'request_invalid');
    }
    $data = json_decode($body, true, 16);
    if (!is_array($data)) {
        rejectRequest(400, 'request_invalid');
    }
    return $data;
}

function limitAttempts(PDO $db, string $scope, int $maximum): void
{
    // Only the server-provided remote address is used, never a client-supplied proxy header.
    $bucket = hash('sha256', $scope . ':' . ($_SERVER['REMOTE_ADDR'] ?? 'local'));
    $now = time();
    query($db, 'DELETE FROM attempts WHERE expires <= ?', [$now]);
    query($db, 'INSERT INTO attempts(bucket, attempts, expires) VALUES (?, 1, ?)
        ON CONFLICT(bucket) DO UPDATE SET attempts = attempts + 1', [$bucket, $now + 600]);
    if ((int)query($db, 'SELECT attempts FROM attempts WHERE bucket = ?', [$bucket])->fetchColumn() > $maximum) {
        rejectRequest(429, 'rate_limited');
    }
}

function username(mixed $value): string
{
    if (!is_string($value) || !preg_match('/\A[\p{L}\p{N}._-]{1,40}\z/u', trim($value))) {
        rejectRequest(422, 'username_invalid');
    }
    return trim($value);
}

function passwordMaterial(string $password): string
{
    // Encode the complete accepted password even on runtimes whose default hash is bcrypt.
    return base64_encode(hash('sha384', $password, true));
}

function newPasswordHash(mixed $value): string
{
    if (!is_string($value) || !preg_match('/\A(?=.*[A-Za-z])(?=.*[0-9])[A-Za-z0-9]{12,}\z/', $value)) {
        rejectRequest(422, 'password_invalid');
    }
    return password_hash(passwordMaterial($value), PASSWORD_DEFAULT);
}

function correctPassword(mixed $value, string $hash): bool
{
    return is_string($value) && password_verify(passwordMaterial($value), $hash);
}

function writeUsername(PDO $db, string $sql, array $args): PDOStatement
{
    try {
        return query($db, $sql, $args);
    } catch (PDOException $e) {
        if ($e->getCode() === '23000') {
            rejectRequest(409, 'username_taken');
        }
        throw $e;
    }
}

function draftNumber(mixed $value, ?float $minimum = null, ?float $maximum = null): string
{
    if ($value === '') {
        return '';
    }
    if (!is_string($value) || strlen($value) > 40 || !is_numeric($value) || !is_finite((float)$value)
        || ($minimum !== null && (float)$value < $minimum) || ($maximum !== null && (float)$value > $maximum)) {
        rejectRequest(422, 'portfolio_invalid');
    }
    return $value;
}

function portfolioSnapshot(mixed $value): array
{
    if (!is_array($value) || !in_array($value['baseCurrency'] ?? null, ['TWD', 'USD'], true)
        || !is_array($value['rows'] ?? null) || !array_is_list($value['rows']) || count($value['rows']) > 100) {
        rejectRequest(422, 'portfolio_invalid');
    }
    $cash = draftNumber($value['cashFlow'] ?? null);
    $holdings = [];
    $symbols = [];
    foreach ($value['rows'] as $row) {
        $symbol = is_array($row) ? ($row['symbol'] ?? null) : null;
        if (!is_string($symbol) || !preg_match('/\A[A-Z0-9^=._-]{1,20}\z/', $symbol) || isset($symbols[$symbol])) {
            rejectRequest(422, 'portfolio_invalid');
        }
        $symbols[$symbol] = true;
        $holdings[] = ['symbol' => $symbol, 'quantity' => draftNumber($row['quantity'] ?? null, 0),
            'weight' => draftNumber($row['weight'] ?? null, 0, 100)];
    }
    return ['rows' => $holdings, 'cashFlow' => $cash, 'baseCurrency' => $value['baseCurrency']];
}

function portfolioId(mixed $value): int
{
    if ((!is_string($value) && !is_int($value)) ||
        filter_var($value, FILTER_VALIDATE_INT, ['options' => ['min_range' => 1]]) === false) {
        rejectRequest(422, 'portfolio_invalid');
    }
    return (int)$value;
}

function portfolioName(mixed $value): string
{
    if (!is_string($value)) {
        rejectRequest(422, 'portfolio_name_invalid');
    }
    $name = trim($value);
    if (!preg_match('/\A[^\p{Cc}\p{Zl}\p{Zp}]{0,80}\z/u', $name)) {
        rejectRequest(422, 'portfolio_name_invalid');
    }
    return $name;
}

function portfolioSummary(array $row, array $snapshot): array
{
    $holdings = $snapshot['rows'];
    return [
        'id' => (int)$row['id'], 'name' => $row['name'], 'savedAt' => $row['saved_at'],
        'symbols' => array_column(array_slice($holdings, 0, 2), 'symbol'), 'count' => count($holdings),
    ];
}

function getPortfolio(PDO $db, int $accountId, int $id): array
{
    $row = query($db, 'SELECT id, name, saved_at, snapshot FROM portfolios WHERE account_id = ? AND id = ?',
        [$accountId, $id])->fetch();
    if (!$row) {
        rejectRequest(404, 'portfolio_not_found');
    }
    $snapshot = json_decode($row['snapshot'], true, 16, JSON_THROW_ON_ERROR);
    return ['portfolio' => $snapshot, 'summary' => portfolioSummary($row, $snapshot)];
}

function savePortfolio(PDO $db, int $accountId, array $body, bool $renameOnly): array
{
    $id = array_key_exists('id', $body) ? portfolioId($body['id']) : null;
    $name = array_key_exists('name', $body) ? portfolioName($body['name']) : null;
    if ($renameOnly && ($id === null || $name === null)) {
        rejectRequest(422, 'portfolio_invalid');
    }
    $snapshot = $renameOnly ? null : json_encode(portfolioSnapshot($body['portfolio'] ?? null), JSON_THROW_ON_ERROR);
    $db->beginTransaction();
    if ($id === null) {
        query($db, "INSERT INTO portfolios(account_id, name, snapshot, saved_at) VALUES (?,?,?,strftime('%Y-%m-%dT%H:%M:%fZ','now'))",
            [$accountId, $name ?? '', $snapshot]);
        $id = (int)$db->lastInsertId();
    } elseif ($renameOnly) {
        query($db, 'UPDATE portfolios SET name = ? WHERE account_id = ? AND id = ?', [$name, $accountId, $id]);
    } else {
        query($db, "UPDATE portfolios SET name = COALESCE(?,name), snapshot = ?, saved_at = strftime('%Y-%m-%dT%H:%M:%fZ','now')
            WHERE account_id = ? AND id = ?", [$name, $snapshot, $accountId, $id]);
    }
    $result = getPortfolio($db, $accountId, $id);
    $db->commit();
    return ['summary' => $result['summary']];
}

function serve(PDO $db): array
{
    $method = $_SERVER['REQUEST_METHOD'] ?? '';
    $action = $_GET['action'] ?? 'session';
    $account = sessionAccount($db);
    if ($method === 'GET' && $action === 'session') {
        return sessionView($account);
    }
    if ($method === 'GET' && in_array($action, ['portfolios', 'portfolio-get', 'portfolio'], true)) {
        if (!$account) {
            rejectRequest(401, 'auth_required');
        }
        verifySessionToken();
        if ($action === 'portfolios') {
            $list = query($db, 'SELECT id, name, saved_at, snapshot FROM portfolios
                WHERE account_id = ? ORDER BY saved_at DESC, id DESC', [$account['id']]);
            $portfolios = [];
            foreach ($list as $row) {
                $portfolios[] = portfolioSummary($row, json_decode($row['snapshot'], true, 16, JSON_THROW_ON_ERROR));
            }
            return ['portfolios' => $portfolios];
        }
        if ($action === 'portfolio-get') {
            return getPortfolio($db, (int)$account['id'], portfolioId($_GET['id'] ?? null));
        }
        $saved = query($db, 'SELECT snapshot FROM portfolios WHERE account_id = ? AND legacy_slot = 1', [$account['id']])->fetchColumn();
        return ['portfolio' => $saved === false ? null : json_decode($saved, true, 16, JSON_THROW_ON_ERROR)];
    }
    if ($method !== 'POST') {
        rejectRequest(405, 'request_invalid');
    }
    $body = requestBody();
    if ($action === 'register') {
        limitAttempts($db, 'register', 15);
        $name = username($body['username'] ?? null);
        $hash = newPasswordHash($body['password'] ?? null);
        writeUsername($db, 'INSERT INTO accounts(username,password_hash) VALUES (?,?)', [$name, $hash]);
        $account = ['id' => $db->lastInsertId(), 'session_version' => 1, 'username' => $name];
        replaceSession($account);
        return sessionView($account);
    }
    if ($action === 'login') {
        limitAttempts($db, 'authenticate', 40);
        $name = username($body['username'] ?? null);
        $account = query($db, 'SELECT * FROM accounts WHERE username = ?', [$name])->fetch();
        $hash = $account['password_hash'] ?? '$2y$12$92IXUNpkjO0rOQ5byMi.Ye4oKoEa3Ro9llC/.og/at2uheWG/igi.';
        if (!correctPassword($body['password'] ?? null, $hash) || !$account) {
            rejectRequest(401, 'credentials_invalid');
        }
        replaceSession($account);
        return sessionView($account);
    }
    if (!$account) {
        rejectRequest(401, 'auth_required');
    }
    $id = $account['id'];
    if ($action === 'portfolio-save' || $action === 'portfolio-rename') {
        return savePortfolio($db, (int)$id, $body, $action === 'portfolio-rename');
    }
    if ($action === 'portfolio-delete') {
        $deleted = query($db, 'DELETE FROM portfolios WHERE id = ? AND account_id = ?', [portfolioId($body['id'] ?? null), $id]);
        if (!$deleted->rowCount()) {
            rejectRequest(404, 'portfolio_not_found');
        }
        return ['ok' => true];
    }
    if ($action === 'portfolio') {
        if (array_key_exists('portfolio', $body) && $body['portfolio'] === null) {
            query($db, 'DELETE FROM portfolios WHERE account_id = ? AND legacy_slot = 1', [$id]);
            return ['ok' => true];
        }
        $snapshot = portfolioSnapshot($body['portfolio'] ?? null);
        query($db, "INSERT INTO portfolios(account_id,snapshot,legacy_slot,saved_at)
            VALUES (?,?,1,strftime('%Y-%m-%dT%H:%M:%fZ','now')) ON CONFLICT(account_id,legacy_slot)
            DO UPDATE SET snapshot = excluded.snapshot, saved_at = excluded.saved_at",
            [$id, json_encode($snapshot, JSON_THROW_ON_ERROR)]);
        return ['ok' => true];
    }
    if ($action === 'logout') {
        replaceSession(null);
        return sessionView(null);
    }
    if (!in_array($action, ['rename', 'password', 'delete'], true)) {
        rejectRequest(400, 'request_invalid');
    }
    limitAttempts($db, 'authenticate', 40);
    if (!correctPassword($body['currentPassword'] ?? null, $account['password_hash'])) {
        rejectRequest(403, 'current_password_invalid');
    }
    if ($action === 'rename') {
        $account['username'] = username($body['username'] ?? null);
        $updated = writeUsername($db, 'UPDATE accounts SET username = ? WHERE id = ? AND session_version = ?',
            [$account['username'], $id, $account['session_version']]);
    } elseif ($action === 'password') {
        $hash = newPasswordHash($body['newPassword'] ?? null);
        $updated = query($db, 'UPDATE accounts SET password_hash = ?, session_version = session_version + 1
            WHERE id = ? AND session_version = ?', [$hash, $id, $account['session_version']]);
        $account['session_version']++;
    } else {
        $updated = query($db, 'DELETE FROM accounts WHERE id = ? AND session_version = ?', [$id, $account['session_version']]);
        $account = null;
    }
    if (!$updated->rowCount()) {
        rejectRequest(401, 'auth_required');
    }
    replaceSession($account);
    return sessionView($account);
}

try {
    umask(0077);
    $directory = getenv('SHAREBALANCE_DATA_DIR') ?: dirname(__DIR__, 3) . '/.sharebalance-data';
    if (!is_dir($directory) && !mkdir($directory, 0700, true) && !is_dir($directory)) {
        throw new RuntimeException('Could not create private storage');
    }
    $directory = realpath($directory);
    $root = realpath($_SERVER['DOCUMENT_ROOT'] ?? '');
    if (!$directory || !$root || str_starts_with($directory . DIRECTORY_SEPARATOR, $root . DIRECTORY_SEPARATOR)) {
        throw new RuntimeException('Storage must be outside the web root');
    }
    startPrivateSession($directory);
    echo json_encode(serve(openDatabase($directory)), JSON_THROW_ON_ERROR | JSON_UNESCAPED_UNICODE);
} catch (Throwable $error) {
    error_log('ShareBalance account API: ' . get_class($error) . ' at line ' . $error->getLine());
    rejectRequest(500, 'server_error');
}
