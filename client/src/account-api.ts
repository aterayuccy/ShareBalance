export interface AccountSession {
  username: string | null;
  accountId: number | null;
  csrf: string;
}

export class AccountApiError extends Error {
  constructor(public readonly code: string) {
    super(code);
  }
}

let session: AccountSession | null = null;
let pendingSession: Promise<AccountSession> | null = null;
const accountChanges = typeof BroadcastChannel === 'function' ? new BroadcastChannel('sharebalance-account') : null;
accountChanges?.addEventListener('message', () => { void getSession().catch(() => {}); });

type AccountQuery = Record<string, string | number>;

async function send<T>(action: string, data?: Record<string, unknown>, query?: AccountQuery): Promise<T> {
  const url = new URL('api/account.php', document.baseURI);
  url.searchParams.set('action', action);
  for (const [key, value] of Object.entries(query ?? {})) {
    url.searchParams.set(key, String(value));
  }
  const request: RequestInit = { credentials: 'same-origin', cache: 'no-store' };
  const headers = new Headers();
  if (action !== 'session' && session) headers.set('X-CSRF-Token', session.csrf);
  if (data !== undefined) {
    request.method = 'POST';
    headers.set('Content-Type', 'application/json');
    request.body = JSON.stringify(data);
  }
  request.headers = headers;
  let response: Response;
  let body;
  try {
    response = await fetch(url, request);
    body = await response.json();
  } catch {
    throw new AccountApiError('server_error');
  }
  if (!response.ok) throw new AccountApiError(body?.error || 'server_error');
  return body;
}

function storeSession(value: AccountSession): AccountSession {
  const validAccount = value.username === null ? value.accountId === null
    : typeof value.username === 'string' && Number.isSafeInteger(value.accountId);
  if (typeof value.csrf !== 'string' || !validAccount) {
    throw new AccountApiError('server_error');
  }
  session = value;
  window.dispatchEvent(new CustomEvent<AccountSession>('sharebalance:session', { detail: value }));
  return value;
}

export function getSession(): Promise<AccountSession> {
  if (pendingSession) return pendingSession;
  pendingSession = send<AccountSession>('session').then(storeSession).finally(() => { pendingSession = null; });
  return pendingSession;
}

export async function accountRequest<T>(action: string, data?: Record<string, unknown>, query?: AccountQuery): Promise<T> {
  if (action !== 'session' && !session) await getSession();
  try {
    const result = await send<T>(action, data, query);
    if (result && typeof result === 'object' && 'csrf' in result) {
      storeSession(result as unknown as AccountSession);
      if (data !== undefined) accountChanges?.postMessage('changed');
    }
    return result;
  } catch (error) {
    if (error instanceof AccountApiError && ['auth_required', 'csrf_invalid'].includes(error.code)) {
      session = null;
      await getSession().catch(() => undefined);
    }
    throw error;
  }
}
