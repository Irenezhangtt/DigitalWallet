import { useEffect, useRef, useState } from 'react';
import { Alert, App, Button, Form, InputNumber, Space, Switch, Table, Tag } from 'antd';
import { api, dollars, post, refreshPages, type MoneyRequest, type Page } from './api';

export default function Admin({ last }: { last: MoneyRequest | null }) {
  const [status, setStatus] = useState<any>({}), [integrity, setIntegrity] = useState<any>(null), [wallets, setWallets] = useState<Page>({ items: [], nextCursor: null });
  const [stats, setStats] = useState<any>({}), [results, setResults] = useState<number[]>([]), [error, setError] = useState('');
  const [form] = Form.useForm(); const { message } = App.useApp();
  const visibleWallets = useRef(20); visibleWallets.current = Math.max(20, wallets.items.length);
  async function refresh() {
    try {
      const [s, w, n] = await Promise.all([api('/api/v1/admin/status'), refreshPages('/api/v1/admin/wallets', visibleWallets.current), api('/api/v1/notifications/admin/stats')]);
      setStatus(s); setWallets(w); setStats(n);
    } catch (e) { setError((e as Error).message); }
  }
  useEffect(() => { void refresh(); api('/bank/admin/config').then(c => form.setFieldsValue(c)).catch(e => setError(e.message)); const timer = setInterval(refresh, 2000); return () => clearInterval(timer); }, []);
  async function config(body: any) {
    try { const c = await api('/bank/admin/config', { method: 'PUT', body: JSON.stringify(body) }); form.setFieldsValue(c); message.success('Bank settings updated'); } catch (e) { setError((e as Error).message); }
  }
  async function repeat(count: number) {
    if (!last) return;
    setResults(await Promise.all(Array.from({ length: count }, async () => {
      try { const response = await fetch(last.path, { method: 'POST', headers: { 'Content-Type': 'application/json', Authorization: `Bearer ${sessionStorage.getItem('wallet.token')}`, 'Idempotency-Key': last.key }, body: JSON.stringify(last.body) }); return response.status; } catch { return 0; }
    })));
    await refresh();
  }
  return <div className="admin-page">{error && <Alert type="error" message={error} closable onClose={() => setError('')} />}
    <section className="admin-section"><div className="section-title"><h2>System status</h2><Button onClick={async () => { await post('/api/v1/admin/reconciliation'); message.success('Reconciliation scheduled'); }}>Reconcile now</Button></div><div className="stat-grid">{Object.entries(status).map(([k, v]) => <div className="stat" key={k}><span>{k.replace(/([A-Z])/g, ' $1')}</span><strong>{typeof v === 'number' ? Math.round(v * 10) / 10 : String(v)}</strong></div>)}</div></section>
    <section className="admin-section"><div className="section-title"><h2>Ledger integrity</h2><Button type="primary" onClick={async () => { try { setIntegrity(await api('/api/v1/admin/integrity')); } catch (e) { setError((e as Error).message); } }}>Run all six checks</Button></div>{integrity ? <><Alert type={integrity.ok ? 'success' : 'error'} message={integrity.ok ? 'All account invariants hold.' : 'An inconsistency was found.'} /><div className="checks">{integrity.checks.map((c: any) => <Tag color={c.ok ? 'green' : 'red'} key={c.id}>{c.id} · {c.detail}</Tag>)}</div><p className="form-hint">Wallets {dollars(integrity.totals.wallets)} · Payout hold {dollars(integrity.totals.payoutHold)} · External bank {dollars(integrity.totals.externalBank)}</p></> : <p className="form-hint">Check double-entry balances, withdrawal reserves and the complete ledger sequence.</p>}</section>
    <section className="admin-section"><h2>Wallets</h2><Table rowKey="walletId" dataSource={wallets.items} pagination={false} scroll={{ x: 650 }} columns={[{ title: 'Username', dataIndex: 'username' }, { title: 'Name', dataIndex: 'displayName' }, { title: 'Balance', dataIndex: 'balance', render: dollars }, { title: 'Reserved', dataIndex: 'reserved', render: dollars }, { title: 'Wallet ID', dataIndex: 'walletId' }]} />{wallets.nextCursor && <Button className="load-more" onClick={async () => { const next = await api<Page>(`/api/v1/admin/wallets?cursor=${wallets.nextCursor}`); setWallets({ items: [...wallets.items, ...next.items], nextCursor: next.nextCursor }); }}>Load more wallets</Button>}</section>
    <section className="admin-section"><h2>Bank simulator</h2><p className="form-hint">Choose a scenario, then make a deposit or withdrawal to see how the platform responds.</p><Space wrap style={{ marginBottom: 24 }}>{[['Normal', {}], ['Slow', { responseDelayMs: 2000, settleDelayMs: 5000 }], ['Down', { down: true }], ['Hang', { hangRate: 1, webhookCopies: 0 }], ['Decline', { declineRate: 1 }], ['Duplicate webhooks', { webhookCopies: 3 }], ['No webhooks', { webhookCopies: 0 }]].map(([name, body]) => <Button key={String(name)} onClick={() => config(body)}>{String(name)}</Button>)}</Space><Form form={form} layout="vertical" onFinish={config}><div className="bank-form"><Form.Item name="down" label="Bank down" valuePropName="checked"><Switch /></Form.Item>{[['responseDelayMs', 'Response delay (ms)', 60000, 1], ['settleDelayMs', 'Settlement delay (ms)', 120000, 1], ['hangRate', 'Hang rate', 1, 0.1], ['declineRate', 'Decline rate', 1, 0.1], ['webhookCopies', 'Webhook copies', 20, 1]].map(([name, text, max, step]) => <Form.Item key={name} name={String(name)} label={text}><InputNumber min={0} max={Number(max)} step={Number(step)} style={{ width: '100%' }} /></Form.Item>)}</div><Button htmlType="submit">Apply settings</Button></Form></section>
    <section className="admin-section"><h2>Request diagnostics</h2><p className="form-hint">{last ? `Last money request: ${last.path} · ${last.key}` : 'Make a payment with this administrator account first.'}</p><Space wrap><Button disabled={!last} onClick={() => repeat(1)}>Repeat last request with the same key</Button><Button disabled={!last} onClick={() => repeat(10)}>Send 10 parallel copies with the same key</Button></Space><div className="checks">{results.map((code, i) => <Tag key={i} color={code >= 200 && code < 300 ? 'green' : code === 409 ? 'gold' : 'red'}>{code || 'Network error'}</Tag>)}</div></section>
    <section className="admin-section"><h2>Events & tools</h2><div className="stat-grid">{Object.entries(stats).map(([k, v]) => <div className="stat" key={k}><span>{k}</span><strong>{String(v)}</strong></div>)}</div><Space wrap style={{ marginTop: 24 }}>{['auth', 'wallet', 'notifications', 'bank'].map(name => <Button href={`/docs/${name}/index.html`} target="_blank" rel="noreferrer" key={name}>{name} API ↗</Button>)}<Button href="/grafana/" target="_blank" rel="noreferrer">Grafana ↗</Button><Button href="/tracing/" target="_blank" rel="noreferrer">Traces ↗</Button></Space></section>
  </div>;
}
