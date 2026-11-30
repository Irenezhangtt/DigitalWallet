#!/usr/bin/env python3
"""Standalone bank HTTP smoke test; Java 21 and a built bank jar, no Docker needed."""
import argparse, hashlib, hmac, http.server, json, os, queue, socket, subprocess, tempfile, threading, time, urllib.error, urllib.request, uuid
from pathlib import Path
root=Path(__file__).resolve().parents[1]
parser=argparse.ArgumentParser();parser.add_argument('--java',default='java');args=parser.parse_args()
key='test-only-api-key';secret='test-only-webhook-secret';received=queue.Queue()
class Receiver(http.server.BaseHTTPRequestHandler):
    def do_POST(self):
        body=self.rfile.read(int(self.headers['Content-Length']));timestamp=self.headers.get('X-Bank-Timestamp','')
        expected=hmac.new(secret.encode(),timestamp.encode()+b'.'+body,hashlib.sha256).hexdigest()
        received.put((json.loads(body),hmac.compare_digest(expected,self.headers.get('X-Bank-Signature',''))))
        self.send_response(200);self.end_headers()
    def log_message(self,*args):pass
server=http.server.ThreadingHTTPServer(('127.0.0.1',0),Receiver)
threading.Thread(target=server.serve_forever,daemon=True).start()
with socket.socket() as s:s.bind(('127.0.0.1',0));port=s.getsockname()[1]
base=f'http://127.0.0.1:{port}'
def call(method,path,body=None,authorized=True,timeout=5):
    headers={'Content-Type':'application/json'}
    if authorized:headers['X-Api-Key']=key
    req=urllib.request.Request(base+path,method=method,headers=headers,data=json.dumps(body).encode() if body is not None else None)
    try:
        with urllib.request.urlopen(req,timeout=timeout) as r:
            raw=r.read();return r.status,json.loads(raw) if 'json' in r.headers.get('Content-Type','') and raw else raw
    except urllib.error.HTTPError as e:return e.code,json.loads(e.read())
def wait(reference,expected):
    end=time.monotonic()+10
    while time.monotonic()<end:
        code,body=call('GET','/bank/v1/transactions/'+reference)
        if code==200 and body['status']==expected:return body
        time.sleep(.1)
    raise AssertionError('Bank did not settle')
log=tempfile.TemporaryFile()
process=subprocess.Popen([args.java,'-jar',str(root/'bank-simulator/target/bank-simulator-1.0.0-SNAPSHOT.jar'),
    '--server.address=127.0.0.1',f'--server.port={port}','--management.tracing.enabled=false',
    '--BANK_API_KEY='+key,'--BANK_WEBHOOK_SECRET='+secret,
    f'--BANK_WEBHOOK_URL=http://127.0.0.1:{server.server_port}/webhook'],stdout=log,stderr=subprocess.STDOUT)
try:
    end=time.monotonic()+40
    while time.monotonic()<end:
        try:
            if call('GET','/actuator/health/readiness')[0]==200:break
        except urllib.error.URLError:time.sleep(.2)
    else:raise AssertionError('Bank did not start')
    assert call('GET','/docs/bank/index.html')[0]==200
    assert call('GET','/docs/bank/openapi')[1]['openapi'].startswith('3.')
    print('PASS bank health, Swagger UI and OpenAPI',flush=True)
    request={'reference':str(uuid.uuid4()),'type':'CHARGE','amount':1250}
    assert call('POST','/bank/v1/transactions',request,authorized=False)[0]==401
    assert call('PUT','/bank/admin/config',{'webhookCopies':3})[0]==200
    code,first=call('POST','/bank/v1/transactions',request);assert code==202
    code,replay=call('POST','/bank/v1/transactions',request);assert code==200 and first['bankTransactionId']==replay['bankTransactionId']
    assert call('POST','/bank/v1/transactions',{**request,'amount':1251})[0]==409
    wait(request['reference'],'SUCCEEDED')
    for _ in range(3):body,valid=received.get(timeout=5);assert valid and body['reference']==request['reference']
    print('PASS API key, reference idempotency, conflict and three valid signed callbacks',flush=True)
    call('PUT','/bank/admin/config',{'down':True})
    assert call('POST','/bank/v1/transactions',{'reference':str(uuid.uuid4()),'type':'CHARGE','amount':100})[0]==503
    call('PUT','/bank/admin/config',{'declineRate':1,'webhookCopies':0})
    ref=str(uuid.uuid4());assert call('POST','/bank/v1/transactions',{'reference':ref,'type':'PAYOUT','amount':100})[0]==202
    assert wait(ref,'FAILED')['reason']=='DECLINED'
    assert call('PUT','/bank/admin/config',{'hangRate':1.1})[0]==400
    print('PASS outage, declined payout and configuration validation',flush=True)
    call('PUT','/bank/admin/config',{'hangRate':1,'webhookCopies':0})
    ref=str(uuid.uuid4())
    try:call('POST','/bank/v1/transactions',{'reference':ref,'type':'PAYOUT','amount':100},timeout=1)
    except (TimeoutError,socket.timeout):pass
    else:raise AssertionError('Expected a response timeout')
    wait(ref,'SUCCEEDED')
    assert call('POST','/bank/admin/reset')[0]==204
    assert call('GET','/bank/admin/transactions')[1]==[]
    print('PASS bank settles despite lost HTTP response; reset restores defaults',flush=True)
finally:
    process.terminate()
    try:process.wait(timeout=10)
    except subprocess.TimeoutExpired:process.kill();process.wait()
    server.shutdown();log.close()
print('Standalone bank smoke suite passed.',flush=True)
