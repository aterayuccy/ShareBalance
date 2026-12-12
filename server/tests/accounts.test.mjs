import test from 'node:test'
import assert from 'node:assert/strict'
import { spawn } from 'node:child_process'
import { DatabaseSync } from 'node:sqlite'
import { once } from 'node:events'
import { access, copyFile, mkdtemp, rm } from 'node:fs/promises'
import { tmpdir } from 'node:os'
import { join } from 'node:path'
import { createServer } from 'node:net'
import { setTimeout as delay } from 'node:timers/promises'
import { fileURLToPath } from 'node:url'

// Build the release JAR first. Each scenario opens an isolated copy of a PHP-format SQLite fixture.
const java = process.env.JAVA_HOME ? join(process.env.JAVA_HOME, 'bin', 'java') : 'java'
const jar = fileURLToPath(new URL('../target/demo-0.0.1-SNAPSHOT.jar', import.meta.url))

function browser(origin) {
  let cookie = ''
  let csrf = ''
  return async (action, data, options = {}) => {
    const params = new URLSearchParams({ action })
    if (options.id !== undefined) params.set('id', String(options.id))
    const response = await fetch(origin + '/api/account?' + params, {
      method: data === undefined ? 'GET' : 'POST',
      headers: {
        Cookie: cookie,
        'Content-Type': 'application/json',
        'X-CSRF-Token': options.csrf ?? csrf,
      },
      body: data === undefined ? undefined : JSON.stringify(data),
    })
    const authCookie = response.headers.getSetCookie().findLast(header => header.startsWith('sharebalance_session='))
    if (authCookie) {
      assert.match(authCookie, /HttpOnly/i)
      cookie = authCookie.split(';')[0]
    }
    const result = await response.json()
    if (result.csrf) csrf = result.csrf
    assert.equal(response.status, options.status ?? 200, action + ': ' + (result.error ?? 'unexpected status'))
    return result
  }
}

const originalPassword = 'a'.repeat(150) + '2'
// Produced by the PHP release for originalPassword.
const originalHash = '$2y$10$rttQvH8Z3D5sS6Yj4Ru3Tu0bK9.xPGLSEnFkxNJjaVCX.e5i5pN/C'

function seedPhpDatabase(file, version) {
  const db = new DatabaseSync(file)
  try {
    db.exec(`
      CREATE TABLE accounts (
        id INTEGER PRIMARY KEY AUTOINCREMENT, username TEXT NOT NULL COLLATE NOCASE UNIQUE,
        password_hash TEXT NOT NULL, session_version INTEGER NOT NULL DEFAULT 1);
      CREATE TABLE attempts (bucket TEXT PRIMARY KEY, attempts INTEGER NOT NULL, expires INTEGER NOT NULL);
    `)
    db.prepare('INSERT INTO accounts(id,username,password_hash,session_version) VALUES (17,?,?,3)')
      .run('Legacy', originalHash)
    if (version === 0) {
      db.exec('CREATE TABLE portfolios (account_id INTEGER PRIMARY KEY REFERENCES accounts(id) ON DELETE CASCADE, snapshot TEXT NOT NULL)')
      db.prepare('INSERT INTO portfolios VALUES (17,?)').run(JSON.stringify(mixedDraft))
      return
    }
    db.exec(`
      CREATE TABLE portfolios (
        id INTEGER PRIMARY KEY AUTOINCREMENT, account_id INTEGER NOT NULL REFERENCES accounts(id) ON DELETE CASCADE,
        name TEXT NOT NULL DEFAULT '', snapshot TEXT NOT NULL, saved_at TEXT,
        legacy_slot INTEGER CHECK (legacy_slot = 1), UNIQUE(account_id, legacy_slot));
      CREATE INDEX portfolios_recent ON portfolios(account_id, saved_at DESC, id DESC);
      PRAGMA user_version = 1;`)
    db.prepare('INSERT INTO accounts(id,username,password_hash) VALUES (18,?,?)').run('OtherOwner', originalHash)
    const insert = db.prepare('INSERT INTO portfolios VALUES (?, ?, ?, ?, ?, ?)')
    insert.run(31, 17, '', JSON.stringify(mixedDraft), null, 1)
    insert.run(42, 17, '長期組合', JSON.stringify(mixedDraft), '2026-11-01T12:00:00.000Z', null)
    insert.run(55, 18, 'Other', JSON.stringify(mixedDraft), '2026-12-01T12:00:00.000Z', null)
    insert.run(90, 18, '', '{}', null, null)
    db.exec('DELETE FROM portfolios WHERE id = 90')
  } finally {
    db.close()
  }
}

async function startAccountServer(t, { version = 1, missing = false } = {}) {
  const directory = await mkdtemp(join(tmpdir(), 'sharebalance-http-'))
  let server
  let closed
  t.after(async () => {
    try {
      if (server) {
        server.kill()
        await closed
      }
    } finally {
      await rm(directory, { recursive: true, force: true })
    }
  })
  const source = join(directory, 'fixture.sqlite')
  const sqlite = join(directory, 'accounts.sqlite')
  if (!missing) {
    seedPhpDatabase(source, version)
    await copyFile(source, sqlite)
  }
  const env = { ...process.env, SHAREBALANCE_DATA_DIR: directory, SHAREBALANCE_ALLOW_CREATE: 'false' }
  const listener = createServer()
  listener.listen(0, '127.0.0.1')
  await once(listener, 'listening')
  const port = listener.address().port
  await new Promise(resolve => listener.close(resolve))
  server = spawn(java, ['-jar', jar, '--server.address=127.0.0.1', '--server.port=' + port], {
    windowsHide: true, env, stdio: ['ignore', 'pipe', 'pipe'],
  })
  let logs = ''
  for (const stream of [server.stdout, server.stderr]) stream.on('data', chunk => { logs = (logs + chunk).slice(-8192) })
  closed = new Promise(resolve => server.once('close', resolve))
  let ready = false
  await once(server, 'spawn')
  const origin = 'http://127.0.0.1:' + port
  const deadline = Date.now() + 60000
  while (Date.now() < deadline && server.exitCode === null) {
    try {
      const response = await fetch(origin + '/api/ready', { signal: AbortSignal.timeout(1500) })
      const expectedStatus = missing ? 503 : 200
      if (response.status === expectedStatus && (await response.json()).status === (missing ? 'unavailable' : 'ready')) {
        ready = true
        break
      }
    } catch { /* The HTTP listener may still be starting. */ }
    await delay(200)
  }
  assert.ok(ready, 'Java /api/ready did not become available. ' + logs)
  return { origin, sqlite, source }
}

test('combined sign-in only creates new usernames and checks existing passwords', async t => {
  const { origin } = await startAccountServer(t)
  const alice = browser(origin)
  const other = browser(origin)
  const [guest] = await Promise.all([alice('session'), other('session')])
  const credentials = { username: 'Alice', password: 'thePassword1' }
  await alice('sign-in', credentials, { csrf: 'wrong', status: 403 })
  const weak = await alice('sign-in', { ...credentials, password: 'tooShort1' }, { status: 422 })
  assert.equal(weak.error, 'password_invalid')
  assert.equal((await alice('session')).accountId, null)

  const [first, second] = await Promise.all([
    alice('sign-in', credentials),
    other('sign-in', { ...credentials, username: 'alice' }),
  ])
  assert.ok(Number.isSafeInteger(first.accountId))
  assert.equal(first.accountId, second.accountId)
  assert.equal(first.username, second.username)
  assert.notEqual(first.csrf, guest.csrf)
  assert.equal((await alice('session')).accountId, first.accountId)
  await other('logout', {})
  const wrong = await other('sign-in', { username: 'ALICE', password: 'anotherPass12' }, { status: 401 })
  assert.equal(wrong.error, 'credentials_invalid')
  assert.equal((await other('session')).accountId, null)
  assert.equal((await other('sign-in', credentials)).accountId, first.accountId)
  await other('logout', {})
  assert.equal((await other('sign-in', { username: 'LEGACY', password: originalPassword })).accountId, 17)
})

test('account and portfolio ownership across real Java HTTP sessions', async t => {
  const { origin } = await startAccountServer(t)
  const alice = browser(origin)
  for (const path of ['/api/account.php', '/api/quote.php']) {
    assert.equal((await fetch(origin + path)).status, 404, path)
  }
  assert.equal((await fetch(origin + '/api/quote')).status, 400)
  const otherSession = browser(origin)
  const bob = browser(origin)
  for (const request of [alice, otherSession, bob]) {
    const session = await request('session')
    assert.equal(session.username, null)
    assert.equal(session.accountId, null)
    assert.equal((await request('portfolio', undefined, { status: 401 })).error, 'auth_required')
  }
  const oldPassword = 'thePassword1' // exactly 12 characters
  const bobPassword = 'differentPass99'
  const password = 'a'.repeat(150) + '2'
  await alice('register', { username: 'Alice', password: oldPassword }, { csrf: 'wrong', status: 403 })
  for (const invalid of ['1234567890ab!', 'lettersOnlyPassword', '123456789012', 'tooShort1']) {
    assert.equal((await alice('register', { username: 'Alice', password: invalid }, { status: 422 })).error, 'password_invalid')
  }
  const firstAccount = await alice('register', { username: 'Alice', password: oldPassword })
  assert.equal(firstAccount.username, 'Alice')
  assert.ok(Number.isSafeInteger(firstAccount.accountId))
  assert.equal((await bob('register', { username: 'alice', password: bobPassword }, { status: 409 })).error, 'username_taken')
  const secondAccount = await bob('register', { username: '乙', password: bobPassword })
  assert.equal(secondAccount.username, '乙')
  assert.notEqual(secondAccount.accountId, firstAccount.accountId)
  assert.equal((await bob('portfolio', undefined, { csrf: firstAccount.csrf, status: 403 })).error, 'csrf_invalid')
  const snapshot = { cashFlow: '-900.5', baseCurrency: 'USD', rows: [
    { symbol: 'AAPL', quantity: '12', weight: '' }, { symbol: '2330.TW', quantity: '0', weight: '50.25' },
  ] }
  await alice('portfolio', { portfolio: snapshot })
  assert.deepEqual(await alice('portfolio'), { portfolio: snapshot })
  assert.equal((await bob('portfolio')).portfolio, null)
  await bob('portfolio', { portfolio: null, account_id: 1 })
  assert.deepEqual(await alice('portfolio'), { portfolio: snapshot })
  await alice('portfolio', { portfolio: { ...snapshot, rows: [snapshot.rows[0], snapshot.rows[0]] } }, { status: 422 })
  await otherSession('login', { username: 'alice', password: oldPassword })
  await alice('rename', { username: '乙', currentPassword: oldPassword }, { status: 409 })
  await alice('rename', { username: '甲', currentPassword: 'wrong' }, { status: 403 })
  const renamed = await alice('rename', { username: '甲', currentPassword: oldPassword })
  assert.equal(renamed.username, '甲')
  assert.equal(renamed.accountId, firstAccount.accountId)
  await alice('password', { currentPassword: oldPassword, newPassword: password })
  assert.equal((await otherSession('session')).username, null)
  await alice('logout', {})
  await alice('login', { username: '甲', password: oldPassword }, { status: 401 })
  await alice('login', { username: '甲', password: 'a'.repeat(150) + '3' }, { status: 401 })
  await alice('login', { username: '甲', password })
  assert.deepEqual(await alice('portfolio'), { portfolio: snapshot })
  await alice('portfolio', { portfolio: null })
  assert.equal((await alice('portfolio')).portfolio, null)
  await alice('portfolio', { portfolio: snapshot })
  await alice('delete', { currentPassword: password })
  await alice('login', { username: '甲', password }, { status: 401 })
  await alice('register', { username: '甲', password })
  assert.equal((await alice('portfolio')).portfolio, null)
  assert.equal((await bob('session')).username, '乙')
})

const mixedDraft = {
  rows: [
    { symbol: '2330.TW', quantity: '12', weight: '40' },
    { symbol: 'VOO', quantity: '4', weight: '50' },
    { symbol: '0050.TW', quantity: '10', weight: '10' },
  ],
  baseCurrency: 'TWD',
  cashFlow: '1500',
}

test('unnamed and named portfolios stay independent across sessions and owners', async t => {
  const { origin } = await startAccountServer(t)
  const alice = browser(origin)
  const bob = browser(origin)
  await alice('session')
  await bob('session')
  await alice('portfolios', undefined, { status: 401 })
  const user = await alice('register', { username: 'Alice', password: 'examplePass123' })
  await bob('register', { username: 'Bob', password: 'examplePass456' })
  const dollars = { ...mixedDraft, baseCurrency: 'USD', cashFlow: '-100' }
  const { summary: first } = await alice('portfolio-save', { portfolio: mixedDraft })
  const { summary: second } = await alice('portfolio-save', { portfolio: dollars })
  const { summary: third } = await alice('portfolio-save', { portfolio: mixedDraft, name: '退休投資' })
  assert.equal(new Set([first.id, second.id, third.id]).size, 3)
  assert.equal(first.name, '')
  assert.equal(second.name, '')
  assert.equal(third.name, '退休投資')
  assert.ok(Number.isFinite(Date.parse(first.savedAt)))
  assert.equal(first.count, 3)
  assert.deepEqual(first.symbols, ['2330.TW', 'VOO'])
  assert.deepEqual((await alice('portfolios')).portfolios.map(p => p.id), [third.id, second.id, first.id])
  assert.deepEqual((await bob('portfolios')).portfolios, [])
  await alice('portfolios', undefined, { csrf: 'invalid', status: 403 })
  await alice('portfolio-save', { portfolio: mixedDraft }, { csrf: 'invalid', status: 403 })

  await bob('portfolio-get', undefined, { id: first.id, status: 404 })
  await bob('portfolio-save', { id: first.id, account_id: user.accountId, portfolio: dollars }, { status: 404 })
  await bob('portfolio-rename', { id: first.id, name: 'wrong owner' }, { status: 404 })
  await bob('portfolio-delete', { id: first.id }, { status: 404 })
  assert.deepEqual(await alice('portfolio-get', undefined, { id: first.id }), { summary: first, portfolio: mixedDraft })

  const edited = { ...dollars, rows: [{ symbol: 'VOO', quantity: '2', weight: '' }] }
  const { summary: renamed } = await alice('portfolio-rename', { id: second.id, name: '第二組' })
  assert.equal(renamed.name, '第二組')
  for (const portfolio of [{ ...edited, cashFlow: '250' }, edited]) {
    const { summary: updated } = await alice('portfolio-save', { id: second.id, portfolio })
    assert.equal(updated.id, second.id)
    assert.equal(updated.name, renamed.name)
    assert.deepEqual(updated.symbols, ['VOO'])
    assert.deepEqual(await alice('portfolio-get', undefined, { id: second.id }), { summary: updated, portfolio })
    const { portfolios } = await alice('portfolios')
    assert.deepEqual(portfolios.map(p => p.id).sort(), [first.id, second.id, third.id].sort())
  }
  assert.deepEqual(await alice('portfolio-get', undefined, { id: first.id }), { summary: first, portfolio: mixedDraft })
  assert.deepEqual(await alice('portfolio-get', undefined, { id: third.id }), { summary: third, portfolio: mixedDraft })

  const { summary: copy } = await alice('portfolio-save', { portfolio: edited })
  assert.notEqual(copy.id, second.id)
  assert.equal((await alice('portfolio-rename', { id: second.id, name: '' })).summary.name, '')
  await alice('portfolio-delete', { id: copy.id })
  await alice('portfolio-get', undefined, { id: copy.id, status: 404 })
  await alice('logout', {})
  await alice('login', { username: 'Alice', password: 'examplePass123' })
  assert.equal((await alice('portfolios')).portfolios.length, 3)
  assert.deepEqual((await alice('portfolio-get', undefined, { id: first.id })).portfolio, mixedDraft)
  assert.deepEqual((await alice('portfolio-get', undefined, { id: second.id })).portfolio, edited)
  assert.equal((await alice('portfolio-get', undefined, { id: third.id })).summary.name, '退休投資')
})

test('old single-slot data migrates once and legacy operations only affect that slot', async t => {
  const { origin } = await startAccountServer(t, { version: 0 })
  const user = browser(origin)
  await user('session')
  const session = await user('login', { username: 'Legacy', password: originalPassword })
  assert.equal(session.accountId, 17)
  const { portfolios } = await user('portfolios')
  assert.equal(portfolios.length, 1)
  const migrated = portfolios[0]
  assert.equal(migrated.name, '')
  assert.equal(migrated.savedAt, null)
  assert.deepEqual((await user('portfolio-get', undefined, { id: migrated.id })).portfolio, mixedDraft)
  assert.deepEqual((await user('portfolios')).portfolios, [migrated])

  const { summary: independent } = await user('portfolio-save', { portfolio: mixedDraft })
  const changed = { ...mixedDraft, cashFlow: '250' }
  await user('portfolio', { portfolio: changed })
  assert.deepEqual((await user('portfolio-get', undefined, { id: migrated.id })).portfolio, changed)
  assert.deepEqual((await user('portfolio-get', undefined, { id: independent.id })).portfolio, mixedDraft)
  await user('portfolio', { portfolio: null })
  assert.deepEqual((await user('portfolios')).portfolios, [independent])
  assert.deepEqual(await user('portfolio'), { portfolio: null })
  await user('portfolio', { portfolio: changed })
  assert.equal((await user('portfolios')).portfolios.length, 2)
  assert.deepEqual((await user('portfolio-get', undefined, { id: independent.id })).portfolio, mixedDraft)
})


test('existing PHP v1 database keeps account IDs, multiple portfolios and PHP-readable writes', async t => {
  const { origin, sqlite, source } = await startAccountServer(t)
  const user = browser(origin)
  await user('session')
  assert.equal((await user('login', { username: 'LEGACY', password: originalPassword })).accountId, 17)
  const before = (await user('portfolios')).portfolios
  assert.deepEqual(before.map(p => [p.id, p.name, p.savedAt]), [
    [42, '長期組合', '2026-11-01T12:00:00.000Z'], [31, '', null],
  ])
  await user('portfolio-get', undefined, { id: 55, status: 404 })
  assert.deepEqual((await user('portfolio-get', undefined, { id: 42 })).portfolio, mixedDraft)
  const { summary } = await user('portfolio-save', { name: 'New', portfolio: mixedDraft })
  assert.ok(summary.id > 90)
  await user('portfolio-rename', { id: 42, name: 'Edited' })

  for (const [file, original] of [[source, true], [sqlite, false]]) {
    const db = new DatabaseSync(file, { readOnly: true })
    try {
      assert.equal(db.prepare('PRAGMA user_version').get().user_version, 1)
      assert.equal(db.prepare('SELECT password_hash FROM accounts WHERE id=17').get().password_hash, originalHash)
      assert.equal(db.prepare('SELECT name FROM portfolios WHERE account_id=17 AND id=42').get().name,
        original ? '長期組合' : 'Edited')
      assert.equal(db.prepare('SELECT count(*) AS n FROM portfolios WHERE account_id=18').get().n, 1)
      const added = db.prepare('SELECT snapshot FROM portfolios WHERE account_id=17 AND id=?').get(summary.id)
      if (original) assert.equal(added, undefined)
      else assert.deepEqual(JSON.parse(added.snapshot), mixedDraft)
      assert.deepEqual(db.prepare('PRAGMA foreign_key_check').all(), [])
    } finally {
      db.close()
    }
  }
})

test('production mode reports unavailable without creating a missing SQLite database', async t => {
  const { origin, sqlite } = await startAccountServer(t, { missing: true })
  const user = browser(origin)
  await user('session')
  await user('login', { username: 'Legacy', password: originalPassword }, { status: 503 })
  await assert.rejects(access(sqlite), { code: 'ENOENT' })
})
