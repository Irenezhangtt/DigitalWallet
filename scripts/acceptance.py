#!/usr/bin/env python3
"""HTTP acceptance suite. --full also stops Kafka and restarts wallet-service.
Uses only Python's standard library. Never prints credentials or access tokens.
"""
import argparse, concurrent.futures, hashlib, hmac, json, os, random, re, secrets, subprocess, time, urllib.request, urllib.error, uuid
from pathlib import Path
ROOT=Path(__file__).resolve().parents[1]
parser=argparse.ArgumentParser();parser.add_argument('--url',default='http://localhost:8080');parser.add_argument('--full',action='store_true');args=parser.parse_args()
BASE=args.url.rstrip('/')
ENV=dict(line.split('=',1) for line in (ROOT/'.env').read_text().splitlines() if '=' in line and not line.startswith('#'))
DOCKER=os.environ.get('DOCKER_BIN','docker')

def request(method,path,token=None,body=None,key=None):
    headers={'Content-Type':'application/json'}
    if token:headers['Authorization']='Bearer '+token
    if key:headers['Idempotency-Key']=key
    req=urllib.request.Request(BASE+path,data=json.dumps(body).encode() if body is not None else None,headers=headers,method=method)
    try:
        with urllib.request.urlopen(req,timeout=30) as r:return r.status,json.loads(r.read() or b'null'),dict(r.headers)
    except urllib.error.HTTPError as e:
        raw=e.read()
        try:body=json.loads(raw or b'null')
        except json.JSONDecodeError:body={'code':'UPSTREAM_UNAVAILABLE','detail':'Proxy has no available upstream'}
        return e.code,body,dict(e.headers)

def ok(method,path,token=None,body=None,key=None,code=None):
    status,b,h=request(method,path,token,body,key)
    assert status==(code or (201 if method=='POST' else 200)),f'{method} {path}: {status} {b}'
    return b

def eventually(fn,timeout=60):
    end=time.monotonic()+timeout;last=None
    while time.monotonic()<end:
        try:
            last=fn()
            if last:return last
        except (AssertionError,urllib.error.URLError,ConnectionError):pass
        time.sleep(.4)
    raise AssertionError(f'Condition did not become true within {timeout}s: {last}')

def compose(*parts,input=None):
    p=subprocess.run([DOCKER,'compose',*parts],cwd=ROOT,input=input,text=True,capture_output=True,timeout=120)
    assert p.returncode==0, f'Docker compose {parts[:2]} failed: {p.stderr[-500:]}'
    return p.stdout

def user(balance=0):
    name='t_'+secrets.token_hex(6);password=secrets.token_urlsafe(16)
    ok('POST','/api/v1/auth/register',body={'username':name,'password':password,'displayName':name})
    token=ok('POST','/api/v1/auth/login',body={'username':name,'password':password},code=200)['accessToken']
    w=ok('POST','/api/v1/wallets',token)
    u={'name':name,'token':token,'wallet':w['id']}
    while balance:
        amount=min(balance,200000);deposit(u,amount);balance-=amount
    return u

def wallet(u):return ok('GET','/api/v1/wallets/me',u['token'])
def money(u,kind,amount,**extra):return request('POST','/api/v1/'+kind,u['token'],{'amount':amount,**extra},str(uuid.uuid4()))
def final(u,kind,id,status='SUCCEEDED'):
    return eventually(lambda:(lambda o:o if o['status']==status else False)(ok('GET',f'/api/v1/{kind}/{id}',u['token'])))
def deposit(u,amount):
    code,op,_=money(u,'deposits',amount);assert code==202,(code,op);final(u,'deposits',op['id']);return op

def send(a,b,amount=1,key=None):return request('POST','/api/v1/transfers',a['token'],{'toWalletId':b['wallet'],'amount':amount,'note':'Acceptance'},key or str(uuid.uuid4()))
def parallel(count,fn,threads=None):
    with concurrent.futures.ThreadPoolExecutor(max_workers=threads or count) as pool:return list(pool.map(fn,range(count)))

def bank(**values):return ok('PUT','/bank/admin/config',body=values,code=200)
def check(label):print('PASS',label,flush=True)

admin=ok('POST','/api/v1/auth/login',body={'username':ENV['ADMIN_USERNAME'],'password':ENV['ADMIN_PASSWORD']},code=200)['accessToken']
bank()
a=user();b=user()
assert wallet(a)['balance']==wallet(b)['balance']==0
assert request('POST','/api/v1/wallets',a['token'])[0]==200
check('B2: register, login and one wallet per user')
op=deposit(a,10000);assert wallet(a)['balance']==10000
check('B3: asynchronous deposit')
code,transfer,_=send(a,b,1250);assert code==201
assert wallet(a)['balance']==8750 and wallet(b)['balance']==1250
check('B4: transfer and balances')
code,wd,_=money(a,'withdrawals',2000);assert code==202
final(a,'withdrawals',wd['id']);assert wallet(a)['balance']==6750
check('B5: withdrawal and balances')
assert send(a,b,10000)[1]['code']=='INSUFFICIENT_FUNDS'
assert send(a,a,1)[1]['code']=='SAME_WALLET'
assert request('GET','/api/v1/wallets/lookup?username=does_not_exist',a['token'])[1]['code']=='WALLET_NOT_FOUND'
assert wallet(a)['balance']==6750
check('B6: invalid operations leave balances unchanged')
assert request('GET','/api/v1/wallets/me')[0]==401
assert request('GET','/api/v1/deposits/'+op['id'],b['token'])[0]==404
notifications=eventually(lambda:(lambda n:n if len(n['items'])>=4 else False)(ok('GET','/api/v1/notifications',a['token'])))
assert request('GET','/api/v1/admin/integrity',a['token'])[0]==403
assert ok('GET','/api/v1/admin/integrity',admin)['ok']
check('B7: authentication, ownership, admin roles and notifications')

if not args.full:
    print('Baseline HTTP suite passed. Run with --full for concurrent/failure scenarios.',flush=True);raise SystemExit(0)

try:
    users=[user(20000) for _ in range(10)]
    rng=random.Random(0x5eed);routes=[(0,1),(1,0)]
    for _ in range(1998):
        sender=rng.randrange(10);recipient=rng.randrange(9)
        if recipient>=sender:recipient+=1
        routes.append((sender,recipient))
    result=parallel(2000,lambda i:send(users[routes[i][0]],users[routes[i][1]]),32)
    assert all(r[0]==201 for r in result)
    assert ok('GET','/api/v1/admin/integrity',admin)['ok'];check('F1: 2,000 seeded random transfers / 32 threads / all invariants')
    x=user(10000);y=user()
    result=parallel(20,lambda i:send(x,y,1000))
    assert sum(r[0]==201 for r in result)==10
    assert sum(r[1].get('code')=='INSUFFICIENT_FUNDS' for r in result)==10
    assert wallet(x)['balance']==0;check('F2: atomic balance checks under concurrency')
    x=user(10000);key=str(uuid.uuid4())
    result=parallel(10,lambda i:send(x,y,100,key))
    assert all(r[0] in (201,409) for r in result)
    assert wallet(x)['balance']==9900;check('F3: concurrent identical idempotency keys')
    assert send(x,y,101,key)[1]['code']=='IDEMPOTENCY_KEY_REUSED';check('F4: changed request body rejected')
    replay=send(x,y,100,key);assert replay[0]==201 and replay[2].get('Idempotent-Replayed')=='true'
    assert wallet(x)['balance']==9900;check('F5: lost-response replay without another transfer')
    rich=user(600000);result=parallel(10,lambda i:send(rich,y,100000))
    assert sum(r[0]==201 for r in result)==5 and wallet(rich)['sentToday']==500000
    assert send(rich,y,1)[1]['code']=='DAILY_LIMIT_EXCEEDED';check('F6: daily limit, sequential and concurrent')
    assert request('GET','/api/v1/transfers/'+transfer['id'],x['token'])[0]==404
    assert request('GET','/api/v1/deposits/'+op['id'],x['token'])[0]==404
    assert request('GET','/api/v1/withdrawals/'+wd['id'],x['token'])[0]==404
    assert request('POST','/api/v1/notifications/'+notifications['items'][0]['id']+'/read',x['token'])[0]==404
    check('F7: ownership isolation for every resource type')
    old=ok('GET','/api/v1/wallets/me/entries?limit=100',x['token'])['items'];seen=set();cursor=None
    while True:
        p=ok('GET','/api/v1/wallets/me/entries?limit=2'+('&cursor='+cursor if cursor else ''),x['token'])
        for entry in p['items']:assert entry['id'] not in seen;seen.add(entry['id'])
        cursor=p['nextCursor']
        if not cursor:break
        assert send(x,y)[0]==201
    assert {entry['id'] for entry in old}<=seen;check('F8: cursor pagination during new postings')
    bank(webhookCopies=3);before=wallet(x)['balance'];dup=deposit(x,1000)
    time.sleep(1);assert wallet(x)['balance']==before+1000;check('F9: duplicate bank webhooks credit once')
    body=json.dumps({'reference':dup['id'],'type':'CHARGE','amount':1000,'status':'SUCCEEDED','reason':None})
    for timestamp,signature in [(str(int(time.time())),'wrong'),(str(int(time.time())-600),None)]:
        signature=signature or hmac.new(ENV['BANK_WEBHOOK_SECRET'].encode(),(timestamp+'.'+body).encode(),hashlib.sha256).hexdigest()
        p=subprocess.run([DOCKER,'compose','exec','-T','wallet-service','wget','-S','-O','-','--post-data='+body,'--header=Content-Type: application/json','--header=X-Bank-Timestamp: '+timestamp,'--header=X-Bank-Signature: '+signature,'http://localhost:8080/internal/webhooks/bank'],cwd=ROOT,capture_output=True,text=True,timeout=15)
        assert '401' in p.stderr
    check('F10: invalid and stale webhook signatures rejected')
    bank(hangRate=1,webhookCopies=0);before=wallet(x)['balance'];code,hanging,_=money(x,'withdrawals',1000);assert code==202
    time.sleep(1);assert wallet(x)['balance']==before-1000
    final(x,'withdrawals',hanging['id']);assert wallet(x)['balance']==before-1000
    check('F11: timeout is unknown; reconciliation confirms payout')
    bank(webhookCopies=3,settleDelayMs=1000);code,racing,_=money(x,'withdrawals',100);assert code==202
    parallel(20,lambda i:request('POST','/api/v1/admin/reconciliation',admin))
    final(x,'withdrawals',racing['id']);assert ok('GET','/api/v1/admin/integrity',admin)['ok']
    check('F12: webhook/reconciliation racing settlement')
    bank(down=True);ids=[]
    for _ in range(3):
        start=time.monotonic();code,o,_=money(x,'withdrawals',100);assert code==202 and time.monotonic()-start<3;ids.append(o['id'])
    bank();ok('POST','/api/v1/admin/reconciliation',admin,code=202)
    for ref in ids:final(x,'withdrawals',ref)
    check('F13: bank outage queues work and recovers')
    bank(declineRate=1);before=wallet(x);code,declined,_=money(x,'withdrawals',100);assert code==202
    final(x,'withdrawals',declined['id'],'FAILED');after=wallet(x)
    assert after['balance']==before['balance'] and after['sentToday']==before['sentToday']
    assert any(e['referenceId']==declined['id'] for e in ok('GET','/api/v1/wallets/me/entries?type=WITHDRAWAL_REVERSAL',x['token'])['items'])
    check('F14: decline restores balance, ledger and daily allowance');bank()
    compose('stop','kafka')
    refs=[]
    for _ in range(3):
        start=time.monotonic();code,t,_=send(x,y);assert code==201 and time.monotonic()-start<3;refs.append(t['id'])
    assert ok('GET','/api/v1/admin/status',admin)['outboxUnsent']>=3
    compose('start','kafka')
    eventually(lambda:ok('GET','/api/v1/admin/status',admin)['outboxUnsent']==0,120)
    eventually(lambda:len({n['referenceId'] for n in ok('GET','/api/v1/notifications?limit=100',x['token'])['items']} & set(refs))==3,60)
    check('F15: Kafka outage does not block API; backlog recovers')
    raw=compose('exec','-T','postgres','psql','-U','postgres','-d','wallet','-tAc',"select body from outbox where aggregate_id='"+refs[0]+"'").strip()
    before=ok('GET','/api/v1/notifications/admin/stats',admin)
    compose('exec','-T','kafka','/opt/kafka/bin/kafka-console-producer.sh','--bootstrap-server','localhost:9092','--topic','wallet.events',input=raw+'\n')
    eventually(lambda:ok('GET','/api/v1/notifications/admin/stats',admin)['duplicatesIgnored']>before['duplicatesIgnored'])
    check('F16: duplicate Kafka event is ignored')
    fake={'eventId':str(uuid.uuid4()),'type':'deposit.succeeded','version':1,'occurredAt':time.strftime('%Y-%m-%dT%H:%M:%SZ',time.gmtime()),'aggregateId':str(uuid.uuid4()),'payload':{'userId':ok('GET','/api/v1/auth/me',x['token'])['id'],'amount':100,'currency':'USD'}}
    compose('exec','-T','kafka','/opt/kafka/bin/kafka-console-producer.sh','--bootstrap-server','localhost:9092','--topic','wallet.events','--property','parse.key=true','--property','key.separator=|',input='malformed|{bad-json\nvalid|'+json.dumps(fake)+'\n')
    eventually(lambda:ok('GET','/api/v1/notifications/admin/stats',admin)['deadLettered']>before['deadLettered'])
    eventually(lambda:any(n['referenceId']==fake['aggregateId'] for n in ok('GET','/api/v1/notifications?limit=100',x['token'])['items']))
    dlt=compose('exec','-T','kafka','/opt/kafka/bin/kafka-console-consumer.sh','--bootstrap-server','localhost:9092','--topic','wallet.events.dlt','--from-beginning','--max-messages','1','--timeout-ms','10000','--property','print.key=true')
    assert 'malformed' in dlt and '{bad-json' in dlt;check('F17: original malformed key/value reaches DLT; next valid event is consumed')
    bank(down=True);before=wallet(x)['balance'];code,restart,_=money(x,'withdrawals',100);assert code==202
    compose('kill','-s','SIGKILL','wallet-service');compose('up','-d','wallet-service');bank()
    final(x,'withdrawals',restart['id']);assert wallet(x)['balance']==before-100
    check('RES-8: process kill/restart recovers pending funds')
    assert ok('GET','/api/v1/admin/integrity',admin)['ok'];check('Final integrity report')
finally:
    bank();compose('start','kafka','wallet-service')
print('Full HTTP acceptance suite passed.',flush=True)
