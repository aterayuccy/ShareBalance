import test from 'node:test'
import assert from 'node:assert/strict'
import { execFileSync, spawn } from 'node:child_process'
import { randomUUID } from 'node:crypto'
import { once } from 'node:events'
import { mkdtemp, rm } from 'node:fs/promises'
import { tmpdir } from 'node:os'
import { join } from 'node:path'
import { createServer } from 'node:net'
import { setTimeout as delay } from 'node:timers/promises'
import { fileURLToPath } from 'node:url'

// Run against a disposable local emulator after building the release JAR.
// PYTHON_BIN must have boto3 for the SQLite import and table cleanup.
const endpoint = new URL(process.env.DYNAMODB_LOCAL_ENDPOINT || 'http://127.0.0.1:8000')
assert.equal(endpoint.protocol, 'http:')
assert.ok(['127.0.0.1', 'localhost', '[::1]'].includes(endpoint.hostname), 'DynamoDB Local must be on loopback')
const python = process.env.PYTHON_BIN || (process.platform === 'win32' ? 'py' : 'python3')
const java = process.env.JAVA_HOME ? join(process.env.JAVA_HOME, 'bin', 'java') : 'java'
const jar = fileURLToPath(new URL('../target/demo-0.0.1-SNAPSHOT.jar', import.meta.url))
const importer = fileURLToPath(new URL('../tools/migrate_sqlite.py', import.meta.url))
const localEnv = { ...process.env, AWS_REGION: 'us-east-1', AWS_ACCESS_KEY_ID: 'local', AWS_SECRET_ACCESS_KEY: 'local',
  AWS_SESSION_TOKEN: '', AWS_EC2_METADATA_DISABLED: 'true', DYNAMODB_LOCAL_ENDPOINT: endpoint.origin }
delete localEnv.AWS_PROFILE
delete localEnv.AWS_DEFAULT_PROFILE

function browser(origin, api = '/api/account') {
  let cookie = ''
  let csrf = ''
  return async (action, data, options = {}) => {
    const params = new URLSearchParams({ action })
    if (options.id !== undefined) params.set('id', String(options.id))
    const response = await fetch(origin + api + '?' + params, {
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

async function startAccountServer(t, seed) {
  const table = 'ShareBalanceTest-' + randomUUID()
  const listener = createServer()
  listener.listen(0, '127.0.0.1')
  await once(listener, 'listening')
  const port = listener.address().port
  await new Promise(resolve => listener.close(resolve))
  const server = spawn(java, ['-jar', jar, '--server.address=127.0.0.1', '--server.port=' + port], {
    windowsHide: true, env: { ...localEnv, DYNAMODB_TABLE: table }, stdio: ['ignore', 'pipe', 'pipe'],
  })
  let logs = ''
  for (const stream of [server.stdout, server.stderr]) stream.on('data', chunk => { logs = (logs + chunk).slice(-8192) })
  const closed = new Promise(resolve => server.once('close', resolve))
  let ready = false
  t.after(async () => {
    server.kill()
    await closed
    if (ready) execFileSync(python, ['-c', 'import boto3,sys; boto3.client("dynamodb", region_name="us-east-1", endpoint_url=sys.argv[1]).delete_table(TableName=sys.argv[2])',
      endpoint.origin, table], { env: localEnv, windowsHide: true })
  })
  await once(server, 'spawn')
  const origin = 'http://127.0.0.1:' + port
  const deadline = Date.now() + 60000
  while (Date.now() < deadline && server.exitCode === null) {
    try {
      const response = await fetch(origin + '/api/ready', { signal: AbortSignal.timeout(1500) })
      if (response.ok && (await response.json()).status === 'ready') { ready = true; break }
    } catch { /* The HTTP listener may still be starting. */ }
    await delay(200)
  }
  assert.ok(ready, 'Java /api/ready did not become available. ' + logs)
  if (seed) await seed(table)
  return origin
}

test('account and portfolio ownership across real Java HTTP sessions', async t => {
  const origin = await startAccountServer(t)
  const alice = browser(origin)
  const otherSession = browser(origin, '/api/account.php') // Cached clients from the PHP release.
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
  const origin = await startAccountServer(t)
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
  const { summary: updated } = await alice('portfolio-save', { id: second.id, portfolio: edited })
  assert.equal(updated.name, '第二組')
  assert.deepEqual(updated.symbols, ['VOO'])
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

async function seedSinglePortfolio(table) {
  const directory = await mkdtemp(join(tmpdir(), 'sharebalance-test-'))
  const database = join(directory, 'accounts.sqlite')
  // Hash produced by the PHP release for 150 "a" characters followed by "2".
  const hash = '$2y$10$rttQvH8Z3D5sS6Yj4Ru3Tu0bK9.xPGLSEnFkxNJjaVCX.e5i5pN/C'
  const script = `
import sqlite3, sys
with sqlite3.connect(sys.argv[1]) as db:
    db.execute("CREATE TABLE accounts (id INTEGER PRIMARY KEY AUTOINCREMENT, username TEXT NOT NULL COLLATE NOCASE UNIQUE, password_hash TEXT NOT NULL, session_version INTEGER NOT NULL DEFAULT 1)")
    db.execute("CREATE TABLE portfolios (account_id INTEGER PRIMARY KEY REFERENCES accounts(id) ON DELETE CASCADE, snapshot TEXT NOT NULL)")
    db.execute("INSERT INTO accounts(id,username,password_hash) VALUES (17,'Legacy',?)", (sys.argv[2],))
    db.execute("INSERT INTO portfolios(account_id,snapshot) VALUES (17,?)", (sys.argv[3],))
`
  try {
    execFileSync(python, ['-c', script, database, hash, JSON.stringify(mixedDraft)], { env: localEnv, windowsHide: true })
    const args = [importer, database, '--region', 'us-east-1', '--table', table, '--endpoint-url', endpoint.origin]
    for (const mode of ['--apply', '--apply', '--verify']) {
      execFileSync(python, [...args, mode], { env: localEnv, windowsHide: true })
    }
  } finally {
    await rm(directory, { recursive: true, force: true })
  }
}

test('old single-slot data migrates once and legacy operations only affect that slot', async t => {
  const origin = await startAccountServer(t, seedSinglePortfolio)
  const user = browser(origin)
  await user('session')
  const session = await user('login', { username: 'Legacy', password: 'a'.repeat(150) + '2' })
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
