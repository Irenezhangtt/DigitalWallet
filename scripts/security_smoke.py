#!/usr/bin/env python3
"""Strict HTTP contract/security checks against the running local demo."""
import argparse,base64,json,secrets,time,urllib.error,urllib.request,uuid
parser=argparse.ArgumentParser();parser.add_argument('--url',default='http://localhost:8080');args=parser.parse_args();BASE=args.url.rstrip('/')
def call(method,path,body=None,token=None,key=None):
    headers={'Content-Type':'application/json'}
    if token:headers['Authorization']='Bearer '+token
    if key is not None:headers['Idempotency-Key']=key
    req=urllib.request.Request(BASE+path,method=method,headers=headers,data=json.dumps(body).encode() if body is not None else None)
    try:
        with urllib.request.urlopen(req,timeout=10) as r:return r.status,json.loads(r.read() or b'null'),dict(r.headers)
    except urllib.error.HTTPError as e:return e.code,json.loads(e.read() or b'null'),dict(e.headers)
def expect(code,method,path,**kwargs):
    result=call(method,path,**kwargs);assert result[0]==code,(method,path,result[0],result[1]);return result
name='sec_'+secrets.token_hex(5);password=secrets.token_urlsafe(16)
expect(400,'POST','/api/v1/auth/register',body={'username':name,'password':'界'*25,'displayName':'Security test'})
expect(201,'POST','/api/v1/auth/register',body={'username':name,'password':password,'displayName':'Security test'})
token=expect(200,'POST','/api/v1/auth/login',body={'username':name,'password':password})[1]['accessToken']
header,payload,_=token.split('.')
decode=lambda s:json.loads(base64.urlsafe_b64decode(s+'='*(-len(s)%4)))
assert decode(header)['alg']=='RS256';claims=decode(payload)
assert claims['exp']-claims['iat']==1800 and claims['iss']=='digital-wallet' and claims['roles']==['USER']
keys=expect(200,'GET','/.well-known/jwks.json')[1]['keys']
assert any(k.get('kid')==decode(header)['kid'] for k in keys)
assert all(not({'d','p','q','dp','dq','qi'}&set(k)) for k in keys)
print('PASS RS256/JWT claims, public-only JWKS and UTF-8 password limit',flush=True)
expect(201,'POST','/api/v1/wallets',token=token)
for amount in [0,-1,1.0,1.5,'100',True,None,200001,9223372036854775808]:
    status,body,headers=expect(400,'POST','/api/v1/deposits',token=token,key=str(uuid.uuid4()),body={'amount':amount})
    assert body['code']=='VALIDATION_FAILED' and body['errors'] and 'traceId' in body
    assert headers.get('Content-Type','').startswith('application/problem+json')
expect(400,'POST','/api/v1/deposits',token=token,body={'amount':1})
expect(400,'POST','/api/v1/deposits',token=token,key='x'*65,body={'amount':1})
for query in ['limit=0','limit=101','cursor=not-a-valid-cursor']:
    expect(400,'GET','/api/v1/wallets/me/entries?'+query,token=token)
assert expect(200,'GET','/api/v1/wallets/me',token=token)[1]['balance']==0
print('PASS strict integer cents, bounds, problem responses, keys and cursor validation',flush=True)
key=str(uuid.uuid4());original=expect(202,'POST','/api/v1/deposits',token=token,key=key,body={'amount':1})
end=time.monotonic()+15
while time.monotonic()<end:
    if expect(200,'GET','/api/v1/deposits/'+original[1]['id'],token=token)[1]['status']=='SUCCEEDED':break
    time.sleep(.2)
else:raise AssertionError('Deposit did not settle')
replay=expect(202,'POST','/api/v1/deposits',token=token,key=key,body={'amount':1})
assert replay[1]==original[1] and replay[2].get('Idempotent-Replayed')=='true'
assert expect(200,'GET','/api/v1/wallets/me',token=token)[1]['balance']==1
expect(401,'GET','/api/v1/wallets/me',token='invalid.token.value')
expect(403,'GET','/api/v1/admin/integrity',token=token)
print('PASS original PENDING replay after settlement, invalid token and admin isolation',flush=True)
unknown='u_'+secrets.token_hex(5)
for _ in range(5):expect(401,'POST','/api/v1/auth/login',body={'username':unknown,'password':'wrong-password'})
limited=expect(429,'POST','/api/v1/auth/login',body={'username':unknown,'password':'wrong-password'})
assert limited[1]['code']=='RATE_LIMITED' and int(limited[2]['Retry-After'])>0
print('PASS login rate limit and Retry-After',flush=True)
for service in ['auth','wallet','notifications','bank']:
    doc=expect(200,'GET',f'/docs/{service}/openapi')[1]
    assert any(s['url'].rstrip('/')==BASE for s in doc['servers']),(service,doc['servers'])
print('PASS OpenAPI server URLs preserve the edge port for Swagger calls',flush=True)
print('Security/contract smoke suite passed.',flush=True)
