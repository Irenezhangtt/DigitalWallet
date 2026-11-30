export class ApiError extends Error {
  constructor(public status: number, public code: string, detail: string) { super(detail); }
}
const messages: Record<string, string> = {
  INSUFFICIENT_FUNDS: 'Your balance is too low for this payment.', SAME_WALLET: 'Choose someone else to send money to.',
  WALLET_NOT_FOUND: 'We could not find that wallet.', RECIPIENT_NOT_FOUND: 'This recipient does not have a wallet.',
  DAILY_LIMIT_EXCEEDED: 'This payment would exceed your daily sending limit.', USERNAME_TAKEN: 'That username is already in use.',
  INVALID_CREDENTIALS: 'The username or password is incorrect.', RATE_LIMITED: 'Too many sign-in attempts. Please wait a minute.',
  REQUEST_IN_PROGRESS: 'This payment is still being processed. Retry with the same key.',
  IDEMPOTENCY_KEY_REUSED: 'This request key belongs to a different payment.', FORBIDDEN: 'You do not have permission to do this.',
  NOT_FOUND: 'This item could not be found.', VALIDATION_FAILED: 'Please check the input values.',
};
export async function api<T = any>(path: string, options: RequestInit = {}): Promise<T> {
  const token = sessionStorage.getItem('wallet.token');
  let response: Response;
  try {
    response = await fetch(path, { ...options, headers: { ...(options.body ? { 'Content-Type': 'application/json' } : {}), ...(token ? { Authorization: `Bearer ${token}` } : {}), ...options.headers } });
  } catch { throw new ApiError(0, 'NETWORK_ERROR', 'Connection interrupted. Retry this payment to safely check its result.'); }
  if (!response.ok) {
    const body = await response.json().catch(() => ({}));
    if (response.status === 401 && !path.endsWith('/login')) {
      sessionStorage.removeItem('wallet.token'); window.dispatchEvent(new Event('wallet:logout'));
    }
    throw new ApiError(response.status, body.code || 'INTERNAL_ERROR', messages[body.code] || body.detail || 'Something went wrong. Please try again.');
  }
  return response.status === 204 ? undefined as T : response.json();
}
export const post = <T = any>(path: string, body?: unknown, key?: string) => api<T>(path, { method: 'POST', body: body === undefined ? undefined : JSON.stringify(body), headers: key ? { 'Idempotency-Key': key } : {} });
export const dollars = (cents: number) => new Intl.NumberFormat('en-US', { style: 'currency', currency: 'USD' }).format(cents / 100);
export function cents(value: string): number {
  if (!/^\d+(\.\d{1,2})?$/.test(value)) throw new Error('Enter a dollar amount with at most two decimal places.');
  const [whole, fraction = ''] = value.split('.'); const amount = BigInt(whole) * 100n + BigInt(fraction.padEnd(2, '0'));
  if (amount > BigInt(Number.MAX_SAFE_INTEGER)) throw new Error('Amount is too large.');
  return Number(amount);
}
export type Wallet = { id: string; username: string; displayName: string; balance: number; reserved: number; dailyLimit: number; sentToday: number };
export type Page = { items: any[]; nextCursor: string | null };
export async function refreshPages(path: string, visibleCount = 20): Promise<Page> {
  const result = await api<Page>(path);
  while (result.nextCursor && result.items.length < Math.max(20, visibleCount)) {
    const next = await api<Page>(`${path}${path.includes('?') ? '&' : '?'}cursor=${result.nextCursor}`);
    result.items.push(...next.items);
    result.nextCursor = next.nextCursor;
  }
  return result;
}
export type MoneyRequest = { path: string; body: any; key: string };
