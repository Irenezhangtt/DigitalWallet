import { useEffect, useRef, useState } from 'react';
import { Alert, App as AntApp, Badge, Button, Checkbox, Form, Input, Modal, Progress, Select, Space, Spin, Table, Tag, Tabs } from 'antd';
import { ArrowDownOutlined, ArrowUpOutlined, BellOutlined, CheckCircleFilled, DashboardOutlined, HistoryOutlined, LogoutOutlined, PlusOutlined, SafetyCertificateOutlined, SendOutlined, WalletOutlined } from '@ant-design/icons';
import { api, ApiError, cents, dollars, post, refreshPages, type MoneyRequest, type Page, type Wallet } from './api';
import Admin from './Admin';

const date = (value: string) => new Date(value).toLocaleString(undefined, { month: 'short', day: 'numeric', hour: '2-digit', minute: '2-digit' });
const status = (value: string) => <Tag color={value === 'FAILED' ? 'red' : value === 'PENDING' ? 'gold' : 'green'}>{value}</Tag>;
const label = (value: string) => value.toLowerCase().replaceAll('_', ' ').replace(/^./, c => c.toUpperCase());

export default function App() {
  const [signedIn, setSignedIn] = useState(!!sessionStorage.getItem('wallet.token'));
  const [user, setUser] = useState<any>(null);
  const [wallet, setWallet] = useState<Wallet | null>(null);
  const [tab, setTab] = useState('home');
  const [entries, setEntries] = useState<Page>({ items: [], nextCursor: null });
  const [entryType, setEntryType] = useState<string | undefined>();
  const [deposits, setDeposits] = useState<Page>({ items: [], nextCursor: null });
  const [withdrawals, setWithdrawals] = useState<Page>({ items: [], nextCursor: null });
  const [notifications, setNotifications] = useState<Page>({ items: [], nextCursor: null });
  const [unread, setUnread] = useState(0), [unreadOnly, setUnreadOnly] = useState(false);
  const [modal, setModal] = useState<string | null>(null), [busy, setBusy] = useState(false), [error, setError] = useState('');
  const [recipient, setRecipient] = useState<any>(null), [operation, setOperation] = useState<any>(null);
  const [form] = Form.useForm();
  const [last, setLast] = useState<MoneyRequest | null>(null);
  const retry = useRef<MoneyRequest | null>(null);
  const loaded = useRef({ entries: 20, deposits: 20, withdrawals: 20, notifications: 20, entryType, unreadOnly });
  loaded.current = { entries: entries.items.length, deposits: deposits.items.length, withdrawals: withdrawals.items.length, notifications: notifications.items.length, entryType, unreadOnly };
  const { message } = AntApp.useApp();

  useEffect(() => {
    const logout = () => {
      sessionStorage.removeItem('wallet.token'); setSignedIn(false); setUser(null); setWallet(null); setModal(null); setLast(null); retry.current = null; setTab('home');
      setEntries({ items: [], nextCursor: null }); setDeposits({ items: [], nextCursor: null }); setWithdrawals({ items: [], nextCursor: null });
      setNotifications({ items: [], nextCursor: null }); setUnread(0); setUnreadOnly(false); setEntryType(undefined); setError('');
    };
    window.addEventListener('wallet:logout', logout); return () => window.removeEventListener('wallet:logout', logout);
  }, []);
  async function refresh() {
    const token = sessionStorage.getItem('wallet.token');
    const me = await api('/api/v1/auth/me');
    const w = await api<Wallet>('/api/v1/wallets/me').catch(e => { if (e instanceof ApiError && e.code === 'WALLET_NOT_FOUND') return null; throw e; });
    const [n, count] = await Promise.all([refreshPages(`/api/v1/notifications?unreadOnly=${unreadOnly}`, loaded.current.notifications), api('/api/v1/notifications/unread-count')]);
    let activity: Page[] | undefined;
    if (w) {
      activity = await Promise.all([
        refreshPages(`/api/v1/wallets/me/entries?${entryType ? `type=${entryType}` : ''}`, loaded.current.entries),
        refreshPages('/api/v1/deposits', loaded.current.deposits), refreshPages('/api/v1/withdrawals', loaded.current.withdrawals)
      ]);
    }
    if (sessionStorage.getItem('wallet.token') !== token || entryType !== loaded.current.entryType || unreadOnly !== loaded.current.unreadOnly) return;
    setUser(me); setWallet(w); setNotifications(n); setUnread(count.count);
    if (activity) { setEntries(activity[0]); setDeposits(activity[1]); setWithdrawals(activity[2]); }
  }
  useEffect(() => {
    if (!signedIn) return;
    let running = false;
    const run = async () => { if (running) return; running = true; try { await refresh(); } catch (e) { if (!(e instanceof ApiError && e.status === 401)) setError((e as Error).message); } finally { running = false; } };
    void run(); const timer = setInterval(run, 2000); return () => clearInterval(timer);
  }, [signedIn, unreadOnly, entryType]);
  useEffect(() => {
    if (!operation || operation.status !== 'PENDING' || !modal) return;
    const timer = setInterval(async () => { try { setOperation(await api(`${operation.path}/${operation.id}`).then(o => ({ ...o, path: operation.path }))); } catch (e) { setError((e as Error).message); } }, 1500);
    return () => clearInterval(timer);
  }, [operation?.id, operation?.status, modal]);

  function open(kind: string) { setModal(kind); setError(''); setOperation(null); setRecipient(null); form.resetFields(); retry.current = null; }
  async function submit(values: any) {
    setBusy(true); setError('');
    try {
      const path = `/api/v1/${modal === 'send' ? 'transfers' : modal === 'deposit' ? 'deposits' : 'withdrawals'}`;
      const body = modal === 'send' ? { toWalletId: recipient.walletId, amount: cents(values.amount), note: values.note || null } : { amount: cents(values.amount) };
      const previous = retry.current;
      const request = previous && previous.path === path && JSON.stringify(previous.body) === JSON.stringify(body) ? previous : { path, body, key: crypto.randomUUID() };
      retry.current = request; setLast(request);
      const result = await post(path, body, request.key);
      retry.current = null; setOperation({ ...result, path }); await refresh();
    } catch (e) {
      if (e instanceof ApiError && e.status > 0 && e.status < 500 && e.code !== 'REQUEST_IN_PROGRESS') retry.current = null;
      setError((e as Error).message);
    } finally { setBusy(false); }
  }
  async function load(path: string, page: Page, setter: (page: Page) => void) {
    try { const next = await api<Page>(`${path}${path.includes('?') ? '&' : '?'}cursor=${page.nextCursor}`); setter({ items: [...page.items, ...next.items.filter(n => !page.items.some(o => o.id === n.id))], nextCursor: next.nextCursor }); } catch (e) { message.error((e as Error).message); }
  }
  const columns = [
    { title: 'TRANSACTION', key: 'type', render: (_: any, e: any) => <div className="transaction"><span className={`transaction-icon ${e.amount > 0 ? 'incoming' : ''}`}>{e.amount > 0 ? <ArrowDownOutlined /> : <ArrowUpOutlined />}</span><div><strong>{label(e.type)}</strong><small>{e.counterparty?.displayName || e.note || 'Bank transfer'}{e.counterparty && e.note ? ` · ${e.note}` : ''}</small></div></div> },
    { title: 'DATE', dataIndex: 'createdAt', render: date, responsive: ['md' as const] },
    { title: 'AMOUNT', dataIndex: 'amount', render: (v: number) => <strong className={v > 0 ? 'positive' : ''}>{v > 0 ? '+' : '−'}{dollars(Math.abs(v))}</strong> },
    { title: 'BALANCE', dataIndex: 'balanceAfter', render: dollars },
  ];
  if (!signedIn) return <Auth onLogin={() => { setError(''); setSignedIn(true); }} />;
  if (!user) return <div className="loading"><Spin size="large" />{error && <Alert message={error} type="error" />}</div>;
  const admin = user.roles.includes('ADMIN');
  return <div className="app-shell">
    <aside className="sidebar"><a className="brand" onClick={() => setTab('home')}><span className="brand-mark">f</span>field<span className="brand-dot">.</span></a><div className="workspace-label">PERSONAL WALLET</div>
      <nav>{[['home', <DashboardOutlined />, 'Overview'], ['activity', <HistoryOutlined />, 'Activity'], ['notifications', <BellOutlined />, 'Notifications'], ...(admin ? [['admin', <SafetyCertificateOutlined />, 'Admin console']] : [])].map(([key, icon, text]) => <button key={String(key)} aria-label={String(text)} className={tab === key ? 'active' : ''} onClick={() => setTab(String(key))}>{icon}<span>{text}</span>{key === 'notifications' && unread > 0 && <Badge count={unread} color="#8f9d7e" />}</button>)}</nav>
      <div className="sidebar-bottom"><div className="secure-note"><SafetyCertificateOutlined /><span>Every move.<br /><strong>Accounted for.</strong></span></div><button className="logout" aria-label="Sign out" onClick={() => window.dispatchEvent(new Event('wallet:logout'))}><LogoutOutlined /> Sign out</button></div>
    </aside>
    <div className="workspace"><header className="topbar"><span>YOUR MONEY, IN GOOD HANDS</span><div><Badge dot={unread > 0}><Button type="text" aria-label="Notifications" icon={<BellOutlined />} onClick={() => setTab('notifications')} /></Badge><div className="avatar">{user.displayName.slice(0, 1).toUpperCase()}</div><span className="topbar-name">{user.displayName}</span></div></header>
      <main><div className="page-heading"><div><div className="eyebrow">{new Date().toLocaleDateString(undefined, { weekday: 'long', month: 'long', day: 'numeric' })}</div><h1>{tab === 'home' ? `Welcome back, ${user.displayName.split(' ')[0]}.` : tab === 'activity' ? 'Your money in motion.' : tab === 'notifications' ? 'You’re all caught up here.' : 'Behind the balance.'}</h1><p>{tab === 'home' ? 'A little clarity for your everyday money.' : tab === 'activity' ? 'Every transaction, with a balance you can follow.' : tab === 'notifications' ? 'The latest on your transfers, deposits and withdrawals.' : 'Check the books, inspect the system and test its resilience.'}</p></div><Tag className="live-tag"><span /> Live updates</Tag></div>
      {error && !modal && <Alert message={error} type="error" closable onClose={() => setError('')} style={{ marginBottom: 20 }} />}
      {!wallet && tab !== 'admin' ? <section className="empty-wallet"><WalletOutlined /><h2>A fresh start for your money.</h2><p>Open your USD wallet to add money, send a little, and keep track of it all.</p><Button type="primary" loading={busy} onClick={async () => { setBusy(true); try { await post('/api/v1/wallets'); await refresh(); } catch (e) { setError((e as Error).message); } finally { setBusy(false); } }}>Open my wallet</Button></section> : <>
      {tab === 'home' && wallet && <><div className="overview-grid"><section className="balance-card"><div className="card-label"><span>AVAILABLE BALANCE</span><span>USD</span></div><div className="balance">{dollars(wallet.balance)}</div><div className="balance-caption">Ready for wherever life takes you.</div><div className="balance-actions"><Button icon={<PlusOutlined />} onClick={() => open('deposit')}>Add money</Button><Button icon={<SendOutlined />} onClick={() => open('send')}>Send money</Button><Button ghost onClick={() => open('withdrawal')}>Withdraw <ArrowUpOutlined /></Button></div><div className="balance-footer"><WalletOutlined /> @{wallet.username}<span>•••• {wallet.id.slice(-6)}</span></div></section><section className="limit-card"><div className="card-label">A LITTLE AT A GLANCE</div><div className="reserved"><span>Reserved for withdrawals</span><strong>{dollars(wallet.reserved)}</strong></div><div className="limit-heading"><span>Sent today</span><strong>{dollars(wallet.sentToday)} <small>/ {dollars(wallet.dailyLimit)}</small></strong></div><Progress percent={wallet.sentToday / wallet.dailyLimit * 100} showInfo={false} strokeColor="#8c9b78" trailColor="#eeeee7" /><p>Your sending limit resets daily at midnight UTC.</p><div className="wallet-id">WALLET ID <code>{wallet.id}</code></div></section></div><div className="section-title"><h2>Recent activity <span>{entries.items.length ? 'YOUR LATEST MOVES' : 'LET’S GET STARTED'}</span></h2><Button type="text" onClick={() => setTab('activity')}>View all activity ↗</Button></div><section className="table-card"><Table rowKey="id" columns={columns} dataSource={entries.items.slice(0, 6)} pagination={false} locale={{ emptyText: 'Your story starts with your first deposit.' }} /></section><div className="bottom-note"><CheckCircleFilled /> Your balance is backed by a complete transaction ledger.</div></>}
      {tab === 'activity' && <Tabs items={[{ key: 'entries', label: 'Statement', children: <><Select allowClear placeholder="All transaction types" value={entryType} style={{ width: 240, marginBottom: 20 }} onChange={v => { setEntries({ items: [], nextCursor: null }); setEntryType(v); }} options={['DEPOSIT', 'TRANSFER_OUT', 'TRANSFER_IN', 'WITHDRAWAL', 'WITHDRAWAL_REVERSAL'].map(v => ({ value: v, label: label(v) }))} /><section className="table-card"><Table rowKey="id" columns={columns} dataSource={entries.items} pagination={false} /></section>{entries.nextCursor && <Button className="load-more" onClick={() => load(`/api/v1/wallets/me/entries?${entryType ? `type=${entryType}` : ''}`, entries, setEntries)}>Load more</Button>}</> }, ...[['Deposits', deposits, setDeposits, 'deposits'], ['Withdrawals', withdrawals, setWithdrawals, 'withdrawals']].map(([name, p, setter, path]) => ({ key: String(path), label: String(name), children: <><Table rowKey="id" dataSource={(p as Page).items} pagination={false} columns={[{ title: 'Amount', dataIndex: 'amount', render: dollars }, { title: 'Status', dataIndex: 'status', render: status }, { title: 'Created', dataIndex: 'createdAt', render: date }, { title: 'Reference', dataIndex: 'id' }, { title: 'Failure reason', dataIndex: 'failureReason' }]} scroll={{ x: 700 }} />{(p as Page).nextCursor && <Button className="load-more" onClick={() => load(`/api/v1/${path}`, p as Page, setter as any)}>Load more</Button>}</> }))]} />}
      {tab === 'notifications' && <section className="notification-card"><div className="notification-toolbar"><Checkbox checked={unreadOnly} onChange={e => { setNotifications({ items: [], nextCursor: null }); setUnreadOnly(e.target.checked); }}>Unread only ({unread})</Checkbox><Button onClick={async () => { await post('/api/v1/notifications/read-all'); setNotifications({ items: [], nextCursor: null }); await refresh(); }}>Mark all as read</Button></div>{notifications.items.length ? notifications.items.map(n => <div key={n.id} className={`notification ${n.read ? '' : 'unread'}`}><span className="transaction-icon incoming"><BellOutlined /></span><div><strong>{n.text}</strong><small>{date(n.createdAt)}</small></div>{!n.read && <Button type="text" onClick={async () => { await post(`/api/v1/notifications/${n.id}/read`); setNotifications(old => ({ ...old, items: old.items.map(x => x.id === n.id ? { ...x, read: true } : x) })); await refresh(); }}>Mark read</Button>}</div>) : <div className="empty-message">No notifications to show.</div>}{notifications.nextCursor && <Button className="load-more" onClick={() => load(`/api/v1/notifications?unreadOnly=${unreadOnly}`, notifications, setNotifications)}>Load more</Button>}</section>}
      {tab === 'admin' && admin && <Admin last={last} />}
      </>}
      <footer><span>field. A little more in balance.</span><span>USD WALLET · DEMO ENVIRONMENT</span></footer></main>
    </div>
    <Modal open={!!modal} title={modal === 'send' ? 'Send a little their way.' : modal === 'deposit' ? 'Make room for what’s next.' : 'Move money to your bank.'} footer={null} onCancel={() => { setModal(null); setError(''); }} destroyOnHidden>
      {error && <Alert message={error} type="error" style={{ marginBottom: 16 }} />}
      {operation ? <div className="operation-result"><CheckCircleFilled /><h2>{operation.status === 'PENDING' ? 'Your bank is processing this.' : operation.status === 'FAILED' ? 'This payment could not be completed.' : 'All taken care of.'}</h2><div className="operation-amount">{dollars(operation.amount)}</div>{status(operation.status)}<p>{operation.failureReason || (operation.status === 'PENDING' ? 'You can close this window. We’ll keep the status up to date.' : 'You can find this payment in your activity.')}</p><code>{operation.id}</code><Button block onClick={() => setModal(null)}>Back to my wallet</Button></div> : <Form form={form} layout="vertical" onFinish={submit} style={{ marginTop: 24 }}>
        {modal === 'send' && <><Form.Item label="Recipient username" name="username" rules={[{ required: true }]}><Input prefix="@" onChange={() => setRecipient(null)} addonAfter={<a onClick={async () => { try { const username = form.getFieldValue('username'); if (!username) return; setRecipient(await api(`/api/v1/wallets/lookup?username=${encodeURIComponent(username)}`)); setError(''); } catch (e) { setError((e as Error).message); } }}>Look up</a>} /></Form.Item>{recipient && <Alert type="success" message={`Sending to ${recipient.displayName} (@${recipient.username})`} style={{ marginBottom: 20 }} />}</>}
        <Form.Item label="Amount in USD" name="amount" rules={[{ required: true }, { pattern: /^\d+(\.\d{1,2})?$/, message: 'Use at most two decimal places.' }]}><Input prefix="$" placeholder="0.00" inputMode="decimal" autoComplete="off" /></Form.Item>
        {modal === 'send' && <Form.Item label="A note (optional)" name="note"><Input.TextArea maxLength={140} showCount placeholder="What’s it for?" /></Form.Item>}
        <p className="form-hint">{modal === 'send' ? 'Confirm the recipient and amount. Completed transfers are final.' : modal === 'deposit' ? 'Your wallet is credited when the bank confirms your deposit.' : 'Funds are reserved now and returned automatically if the bank declines.'}</p>
        <Button block type="primary" htmlType="submit" loading={busy} disabled={modal === 'send' && !recipient}>{retry.current ? 'Retry this payment safely' : modal === 'send' ? 'Confirm & send' : modal === 'deposit' ? 'Add money' : 'Confirm withdrawal'}</Button>
      </Form>}
    </Modal>
  </div>;
}

function Auth({ onLogin }: { onLogin: () => void }) {
  const [register, setRegister] = useState(false), [busy, setBusy] = useState(false), [error, setError] = useState('');
  const [form] = Form.useForm();
  async function submit(values: any) {
    setBusy(true); setError('');
    try {
      if (register) await post('/api/v1/auth/register', values);
      const result = await post('/api/v1/auth/login', { username: values.username, password: values.password });
      sessionStorage.setItem('wallet.token', result.accessToken); onLogin();
    } catch (e) { setError((e as Error).message); } finally { setBusy(false); }
  }
  return <div className="auth-shell"><section className="auth-story"><a className="brand"><span className="brand-mark">f</span>field.</a><div className="auth-copy"><div className="eyebrow">A LITTLE MORE IN BALANCE</div><h1>Good things <br />start with <br /><em>a little clarity.</em></h1><p>A simpler place to send, save your steps,<br />and keep your everyday money in view.</p></div><div className="orbit orbit-one" /><div className="orbit orbit-two" /><div className="auth-bottom"><SafetyCertificateOutlined /> Thoughtfully built. Every cent accounted for.</div></section><section className="auth-form"><div className="auth-form-inner"><div className="eyebrow">YOUR EVERYDAY WALLET</div><h2>{register ? 'Make yourself at home.' : 'A familiar place to land.'}</h2><p>{register ? 'Create an account to get started with Field.' : 'Sign in and pick up right where you left off.'}</p>{error && <Alert message={error} type="error" style={{ marginBottom: 20 }} />}<Form form={form} layout="vertical" onFinish={submit} requiredMark={false}>
      {register && <Form.Item name="displayName" label="Your name" rules={[{ required: true }, { max: 50 }]}><Input autoComplete="name" placeholder="Alice Chen" /></Form.Item>}
      <Form.Item name="username" label="Username" rules={[{ required: true }, ...(register ? [{ pattern: /^[a-z0-9_]{3,20}$/, message: 'Use 3–20 lowercase letters, numbers or underscores.' }] : [])]}><Input autoComplete="username" placeholder="your_username" /></Form.Item>
      <Form.Item name="password" label="Password" rules={[{ required: true }, ...(register ? [{ min: 8, max: 72 }] : [])]}><Input.Password autoComplete={register ? 'new-password' : 'current-password'} placeholder={register ? 'At least 8 characters' : 'Your password'} /></Form.Item><Button type="primary" block htmlType="submit" loading={busy}>{register ? 'Create my account' : 'Sign in'} <ArrowUpOutlined rotate={45} /></Button>
    </Form><div className="auth-switch">{register ? 'Already feeling at home?' : 'New around here?'} <Button type="link" onClick={() => { setRegister(!register); setError(''); form.resetFields(); }}>{register ? 'Sign in' : 'Create an account'}</Button></div><div className="demo-note">DEMO ENVIRONMENT · NO REAL MONEY</div></div></section></div>;
}
