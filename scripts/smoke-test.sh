#!/usr/bin/env bash
set -euo pipefail
# Run from the repository root. Add --unavailable to briefly stop book-service.
cd "$(dirname "$0")/.."
python3 -u - "$@" <<'PYTHON'
import json, os, sys, time, urllib.request, urllib.error, subprocess, uuid
sys.path.insert(0,'scripts')
from nacos_admin import NacosAdmin, settings
config=settings()
def published(service,target):
    port=next(p['published'] for p in config['services'][service]['ports'] if p['target']==target)
    return f'http://127.0.0.1:{port}'
reader=os.getenv('READER_URL',published('reader-service',8080))
book=os.getenv('BOOK_URL',published('book-service',8080))
loan=os.getenv('LOAN_URL',published('loan-service',8080))
console=os.getenv('NACOS_CONSOLE_URL',published('nacos',8080))
with urllib.request.urlopen(console+'/',timeout=10) as response:
    assert response.status==200
    assert 'text/html' in response.headers.get('Content-Type','')
    print(f'NACOS CONSOLE GET {console}/ -> HTTP {response.status}')
admin=NacosAdmin(config)
admin.login()
print(f'NACOS namespace={admin.namespace} group={admin.group}')
def registered(name):
    rows=admin.services()['pageItems']
    if not any(row['name']==name and row['ipCount']>0 for row in rows):
        return []
    return admin.instances(name)
def show_instances(name,instances):
    print('NACOS '+name+' '+json.dumps([
        {key:i[key] for key in ('ip','port','healthy','enabled')} for i in instances]))
def wait_instances(name,available):
    for attempt in range(60):
        instances=registered(name)
        healthy=[i for i in instances if i['healthy'] and i['enabled']]
        if (available and healthy) or (not available and not instances):
            show_instances(name,instances)
            return
        time.sleep(2)
    raise RuntimeError(f'Nacos registration state did not converge: {name}, available={available}')
def request(base,path,method='GET',body=None,expected=200):
    raw=None if body is None else json.dumps(body).encode()
    if body is not None: print('Request body: '+json.dumps(body,ensure_ascii=False))
    req=urllib.request.Request(base+path,data=raw,method=method,headers={'Content-Type':'application/json'})
    try:
        with urllib.request.urlopen(req,timeout=10) as response: status=response.status; text=response.read().decode()
    except urllib.error.HTTPError as ex: status=ex.code;text=ex.read().decode()
    print(f'{method} {base}{path} -> HTTP {status}')
    print(text)
    assert status==expected,(status,expected,text)
    return json.loads(text) if text else None
def count(): return len(request(loan,'/api/loans'))
for name in ('reader-service','book-service','loan-service'):
    wait_instances(name,True)
for url in [reader,book,loan]:
    for attempt in range(90):
        try:
            result=request(url,'/actuator/health')
            assert result['status']=='UP';break
        except (OSError,AssertionError): time.sleep(2)
    else: raise RuntimeError('Service did not become healthy: '+url)
r=request(reader,'/api/readers','POST',{'name':'王超浩'},201)
b=request(book,'/api/books','POST',{'title':'服务注册与发现实践','author':'王超浩','isbn':'W07-'+uuid.uuid4().hex[:12]},201)
c=next(c for c in request(book,'/api/copies') if c['bookId']==b['id'])
before=count()
l=request(loan,'/api/loans','POST',{'readerId':r['id'],'copyId':c['id']},201)
assert count()==before+1
assert request(book,f"/api/copies/{c['id']}")['borrowed'] is True
print('SUCCESS: loan rows +1; copy.borrowed=true')
request(loan,'/api/loans','POST',{'readerId':r['id'],'copyId':c['id']},409)
assert count()==before+1
request(loan,f"/api/loans/{l['id']}/return",'POST')
assert request(book,f"/api/copies/{c['id']}")['borrowed'] is False
assert request(loan,f"/api/loans/{l['id']}")['returnedAt'] is not None
print('RETURN: returnedAt set; copy.borrowed=false')
before=count()
request(loan,'/api/loans','POST',{'readerId':9223372036854775807,'copyId':c['id']},404)
assert count()==before
assert request(book,f"/api/copies/{c['id']}")['borrowed'] is False
print('MISSING READER: HTTP 404; loan rows unchanged; copy remains available')
request(loan,'/api/loans','POST',{'readerId':r['id'],'copyId':9223372036854775807},404)
assert count()==before
print('MISSING COPY: HTTP 404; loan rows unchanged')
if '--unavailable' in sys.argv:
    # Fresh valid parameters ensure the failure comes from the missing dependency.
    r2=request(reader,'/api/readers','POST',{'name':'第七周下线恢复验证'},201)
    b2=request(book,'/api/books','POST',{'title':'下线恢复验证','author':'王超浩','isbn':'W07-'+uuid.uuid4().hex[:12]},201)
    c2=next(c for c in request(book,'/api/copies') if c['bookId']==b2['id'])
    before=count()
    wait_instances('book-service',True)
    book_services=[s for s in ('book-service','book-service-2') if s in config['services']]
    try:
        subprocess.run(['docker','compose','stop',*book_services],check=True)
        wait_instances('book-service',False)
        request(loan,'/api/loans','POST',{'readerId':r2['id'],'copyId':c2['id']},503)
        assert count()==before
        print('UNAVAILABLE: HTTP 503; loan rows unchanged')
    finally:
        subprocess.run(['docker','compose','start',*book_services],check=True)
    for attempt in range(90):
        try:
            assert request(book,'/actuator/health')['status']=='UP';break
        except (OSError,AssertionError): time.sleep(2)
    else: raise RuntimeError('book-service did not recover')
    wait_instances('book-service',True)
    assert request(book,f"/api/copies/{c2['id']}")['borrowed'] is False
    recovered=request(loan,'/api/loans','POST',{'readerId':r2['id'],'copyId':c2['id']},201)
    assert count()==before+1
    assert request(book,f"/api/copies/{c2['id']}")['borrowed'] is True
    print('RECOVERED: discovered dependency; borrow HTTP 201; loan rows +1; copy.borrowed=true')
    request(loan,f"/api/loans/{recovered['id']}/return",'POST')
print('ALL SMOKE CHECKS PASSED')
PYTHON
