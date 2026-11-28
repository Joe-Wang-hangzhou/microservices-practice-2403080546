#!/usr/bin/env bash
set -euo pipefail
# Run from the repository root. Add --skip-unavailable to skip stopping book-service instances.
cd "$(dirname "$0")/.."
python3 -u - "$@" <<'PYTHON'
from datetime import datetime, timedelta, timezone
import json
import os
import subprocess
import sys
import time
import urllib.error
import urllib.request
import uuid

sys.path.insert(0, 'scripts')
from nacos_admin import NacosAdmin, settings

config = settings()


def published(service, target):
    port = next(p['published'] for p in config['services'][service]['ports'] if p['target'] == target)
    return f'http://127.0.0.1:{port}'


reader = os.getenv('READER_URL', published('reader-service', 8080))
book = os.getenv('BOOK_URL', published('book-service', 8080))
book2 = os.getenv('BOOK_URL_2', published('book-service-2', 8080))
loan = os.getenv('LOAN_URL', published('loan-service', 8080))
console = os.getenv('NACOS_CONSOLE_URL', published('nacos', 8080))

with urllib.request.urlopen(console + '/', timeout=10) as response:
    assert response.status == 200
    assert 'text/html' in response.headers.get('Content-Type', '')
    print(f'NACOS CONSOLE GET {console}/ -> HTTP {response.status}')

admin = NacosAdmin(config)
admin.login()
print(f'NACOS namespace={admin.namespace} group={admin.group}')


def registered(name):
    rows = admin.services()['pageItems']
    if not any(row['name'] == name and row['ipCount'] > 0 for row in rows):
        return []
    return admin.instances(name)


def show_instances(name, instances):
    print('NACOS ' + name + ' ' + json.dumps([
        {key: i[key] for key in ('ip', 'port', 'healthy', 'enabled')} for i in instances
    ]))


def wait_instances(name, min_healthy):
    for _ in range(60):
        instances = registered(name)
        healthy = [i for i in instances if i['healthy'] and i['enabled']]
        endpoints = {(i['ip'], i['port']) for i in healthy}
        if min_healthy == 0 and not instances:
            show_instances(name, instances)
            return instances
        if min_healthy > 0 and len(healthy) >= min_healthy and len(endpoints) >= min_healthy:
            show_instances(name, instances)
            return instances
        time.sleep(2)
    raise RuntimeError(f'Nacos registration state did not converge: {name}, min_healthy={min_healthy}')


def call(base, path, method='GET', body=None, expected=200):
    raw = None if body is None else json.dumps(body).encode()
    if body is not None:
        print('Request body: ' + json.dumps(body, ensure_ascii=False))
    req = urllib.request.Request(base + path, data=raw, method=method, headers={'Content-Type': 'application/json'})
    try:
        with urllib.request.urlopen(req, timeout=10) as response:
            status = response.status
            headers = {k.lower(): v for k, v in response.headers.items()}
            text = response.read().decode()
    except urllib.error.HTTPError as ex:
        status = ex.code
        headers = {k.lower(): v for k, v in ex.headers.items()}
        text = ex.read().decode()
    print(f'{method} {base}{path} -> HTTP {status}')
    if headers.get('x-book-service-instance'):
        print(f"X-Book-Service-Instance: {headers['x-book-service-instance']}")
    if headers.get('x-service-instance'):
        print(f"X-Service-Instance: {headers['x-service-instance']}")
    print(text)
    assert status == expected, (status, expected, text)
    return (json.loads(text) if text else None), headers


def request(base, path, method='GET', body=None, expected=200):
    data, _ = call(base, path, method=method, body=body, expected=expected)
    return data


def wait_health(url, expected_instance=None):
    for _ in range(90):
        try:
            result, headers = call(url, '/actuator/health')
            assert result['status'] == 'UP'
            if expected_instance is not None:
                assert headers.get('x-service-instance') == expected_instance, (
                    headers.get('x-service-instance'), expected_instance)
            return
        except (OSError, AssertionError):
            time.sleep(2)
    raise RuntimeError('Service did not become healthy: ' + url)


def count():
    return len(request(loan, '/api/loans'))


wait_instances('reader-service', 1)
wait_instances('book-service', 2)
wait_instances('loan-service', 1)

wait_health(reader)
wait_health(book, 'book-service-1')
wait_health(book2, 'book-service-2')
wait_health(loan)

start_iso = (datetime.now(timezone.utc) - timedelta(seconds=1)).strftime('%Y-%m-%dT%H:%M:%SZ')

r = request(reader, '/api/readers', 'POST', {'name': '王超浩-E2E'}, 201)
b1 = request(book, '/api/books', 'POST', {
    'title': '服务通信与负载均衡-A',
    'author': '王超浩',
    'isbn': 'W08A-' + uuid.uuid4().hex[:10],
}, 201)
b2 = request(book, '/api/books', 'POST', {
    'title': '服务通信与负载均衡-B',
    'author': '王超浩',
    'isbn': 'W08B-' + uuid.uuid4().hex[:10],
}, 201)
copies = request(book, '/api/copies')
c1 = next(c for c in copies if c['bookId'] == b1['id'])
c2 = next(c for c in copies if c['bookId'] == b2['id'])

seen_instances = []
before = count()

l1, h1 = call(loan, '/api/loans', 'POST', {'readerId': r['id'], 'copyId': c1['id']}, 201)
seen_instances.append(h1.get('x-book-service-instance'))
assert count() == before + 1
assert request(book, f"/api/copies/{c1['id']}")['borrowed'] is True

request(loan, '/api/loans', 'POST', {'readerId': r['id'], 'copyId': c1['id']}, 409)
assert count() == before + 1

ret1, h2 = call(loan, f"/api/loans/{l1['id']}/return", 'POST')
seen_instances.append(h2.get('x-book-service-instance'))
assert ret1['returnedAt'] is not None
assert request(book, f"/api/copies/{c1['id']}")['borrowed'] is False

l2, h3 = call(loan, '/api/loans', 'POST', {'readerId': r['id'], 'copyId': c2['id']}, 201)
seen_instances.append(h3.get('x-book-service-instance'))
assert count() == before + 2
assert request(book, f"/api/copies/{c2['id']}")['borrowed'] is True

ret2, h4 = call(loan, f"/api/loans/{l2['id']}/return", 'POST')
seen_instances.append(h4.get('x-book-service-instance'))
assert ret2['returnedAt'] is not None
assert request(book, f"/api/copies/{c2['id']}")['borrowed'] is False

print('LOAD BALANCER INSTANCES OBSERVED (headers):', seen_instances)
assert {'book-service-1', 'book-service-2'}.issubset(set(seen_instances)), seen_instances


def service_logs(service_name):
    return subprocess.check_output(
        ['docker', 'compose', 'logs', '--no-color', '--since', start_iso, service_name],
        text=True,
    )


logs_b1 = [line for line in service_logs('book-service').splitlines()
           if 'Book instance [book-service-1] handling POST /api/copies/' in line]
logs_b2 = [line for line in service_logs('book-service-2').splitlines()
           if 'Book instance [book-service-2] handling POST /api/copies/' in line]
logs_loan = [line for line in service_logs('loan-service').splitlines()
             if 'Feign ' in line]

assert logs_b1, 'Expected book-service-1 to handle /api/copies/ requests'
assert logs_b2, 'Expected book-service-2 to handle /api/copies/ requests'
assert logs_loan, 'Expected loan-service Feign logs'

print('--- PROOF: book-service logs ---')
print('\n'.join(logs_b1))
print('--- PROOF: book-service-2 logs ---')
print('\n'.join(logs_b2))
print('--- PROOF: loan-service Feign logs ---')
print('\n'.join(logs_loan))

before = count()
request(loan, '/api/loans', 'POST', {'readerId': 9223372036854775807, 'copyId': c1['id']}, 404)
assert count() == before
assert request(book, f"/api/copies/{c1['id']}")['borrowed'] is False

request(loan, '/api/loans', 'POST', {'readerId': r['id'], 'copyId': 9223372036854775807}, 404)
assert count() == before

if '--skip-unavailable' not in sys.argv:
    r2 = request(reader, '/api/readers', 'POST', {'name': '第八周不可用恢复验证'}, 201)
    b3 = request(book, '/api/books', 'POST', {
        'title': '依赖不可用恢复验证',
        'author': '王超浩',
        'isbn': 'W08U-' + uuid.uuid4().hex[:10],
    }, 201)
    c3 = next(c for c in request(book, '/api/copies') if c['bookId'] == b3['id'])
    before = count()
    wait_instances('book-service', 2)
    try:
        subprocess.run(['docker', 'compose', 'stop', 'book-service', 'book-service-2'], check=True)
        wait_instances('book-service', 0)
        err, _ = call(loan, '/api/loans', 'POST', {'readerId': r2['id'], 'copyId': c3['id']}, 503)
        assert err and 'book-service' in err.get('detail', ''), err
        assert count() == before
        print('UNAVAILABLE: HTTP 503; loan rows unchanged')
    finally:
        subprocess.run(['docker', 'compose', 'start', 'book-service', 'book-service-2'], check=True)

    wait_health(book, 'book-service-1')
    wait_health(book2, 'book-service-2')
    wait_instances('book-service', 2)
    assert request(book, f"/api/copies/{c3['id']}")['borrowed'] is False
    recovered, rec_headers = call(loan, '/api/loans', 'POST', {'readerId': r2['id'], 'copyId': c3['id']}, 201)
    assert count() == before + 1
    assert request(book, f"/api/copies/{c3['id']}")['borrowed'] is True
    print(f"RECOVERED: instance={rec_headers.get('x-book-service-instance')}; borrow HTTP 201; loan rows +1")
    request(loan, f"/api/loans/{recovered['id']}/return", 'POST')

print('ALL E2E CHECKS PASSED')
PYTHON
