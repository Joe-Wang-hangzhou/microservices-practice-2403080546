#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")/.."
python3 -u - <<'PYTHON'
import datetime
import json
import re
import subprocess
import sys
import time
import urllib.request
import uuid

sys.path.insert(0, 'scripts')
from nacos_admin import settings
from nacos_config import NacosConfig

config = settings()
admin = NacosConfig(config)
admin.login()
namespace = admin.namespace
group = admin.group
port = next(p['published'] for p in config['services']['gateway-service']['ports'] if p['target'] == 8080)
base = f'http://127.0.0.1:{port}'
token = None


def request(path, body=None):
    headers = {'Content-Type': 'application/json'}
    if token:
        headers['Authorization'] = 'Bearer ' + token
    data = None if body is None else json.dumps(body).encode()
    with urllib.request.urlopen(urllib.request.Request(base + path, data=data, headers=headers), timeout=10) as r:
        return json.load(r)


def fingerprint():
    ids = subprocess.check_output(['docker', 'compose', 'ps', '-q',
        'gateway-service', 'reader-service', 'book-service', 'book-service-2', 'loan-service'], text=True).split()
    rows = json.loads(subprocess.check_output(['docker', 'inspect', *ids], text=True))
    return {r['Name']: (r['Id'], r['Image'], r['State']['StartedAt'], r['RestartCount']) for r in rows}


def number(content, key):
    match = re.search(r'^\s*' + re.escape(key) + r':\s*(\d+)\s*$', content, re.M)
    assert match, f'Missing numeric property: {key}'
    return int(match.group(1))


def set_days(content, days):
    changed, count = re.subn(r'(?m)^(\s*loan-days:)\s*\d+\s*$', lambda m: m[1] + ' ' + str(days), content)
    assert count == 1, 'Expected one loan-days property'
    return changed


def wait_days(days):
    for _ in range(30):
        current = request('/api/loans/config')
        if current['library.loan-days'] == days:
            return current
        time.sleep(1)
    raise AssertionError(f'Configuration did not refresh to {days}')


login = request('/api/auth/login', {'username': 'admin', 'password': 'Admin@123456'})
token = login['accessToken']
reader_id = login['user']['id']
original = admin.read_config(namespace, 'loan-service.yaml', group)
old_days = number(original, 'loan-days')
new_days = 14 if old_days != 14 else 21
other_namespace = 'library-test' if namespace != 'library-test' else 'library-dev'
other_original = admin.read_config(other_namespace, 'loan-service.yaml', group)
other_days = number(other_original, 'loan-days')
containers_before = fingerprint()
loans = []


def borrow_and_check(days):
    book = request('/api/books', {
        'title': '配置管理实践', 'author': '王超浩', 'isbn': 'W10-' + uuid.uuid4().hex[:14]})
    copies = request('/api/copies')
    copy = next(c for c in copies if c['bookId'] == book['id'])
    loan = request('/api/loans', {'readerId': reader_id, 'copyId': copy['id']})
    loans.append(loan['id'])
    actual = (datetime.date.fromisoformat(loan['dueAt']) - datetime.date.fromisoformat(loan['borrowedAt'])).days
    assert actual == days, f'Loan period {actual} != {days}'
    print(f'BORROW id={loan["id"]} borrowedAt={loan["borrowedAt"]} dueAt={loan["dueAt"]} days={actual}')
    return loan


try:
    print(f'NACOS namespace={namespace} group={group}')
    common = admin.read_config(namespace, 'library-common.yaml', group)
    for service, path in [('book-service', 'books'), ('reader-service', 'readers'), ('loan-service', 'loans')]:
        current = request('/api/' + path + '/config')
        assert current['namespace'] == namespace
        assert current['sharedConfig'] == namespace
        assert current['maximumPoolSize'] == number(common, 'maximum-pool-size')
        assert current['dataId'] == service + '.yaml'
        print('READ ' + json.dumps(current, ensure_ascii=False))
    assert request('/api/readers/config')['app.jwt.expiration-seconds'] == number(
        admin.read_config(namespace, 'reader-service.yaml', group), 'expiration-seconds')
    assert request('/api/books/config')['library.stock-warning-threshold'] == number(
        admin.read_config(namespace, 'book-service.yaml', group), 'stock-warning-threshold')
    wait_days(old_days)
    first = borrow_and_check(old_days)
    print(f'PUBLISH {namespace}/loan-service.yaml: loan-days {old_days} -> {new_days}')
    admin.publish(namespace, 'loan-service.yaml', set_days(original, new_days), group)
    print('REFRESH ' + json.dumps(wait_days(new_days), ensure_ascii=False))
    borrow_and_check(new_days)
    assert request('/api/loans/' + str(first['id']))['dueAt'] == first['dueAt']
    print('EXISTING LOAN: dueAt unchanged')
    assert admin.read_config(other_namespace, 'loan-service.yaml', group) == other_original
    print(f'ISOLATION: {other_namespace} loan-days={other_days}, unchanged')
    admin.publish(other_namespace, 'loan-service.yaml', set_days(other_original, other_days + 1), group)
    assert number(admin.read_config(other_namespace, 'loan-service.yaml', group), 'loan-days') == other_days + 1
    time.sleep(3)
    assert request('/api/loans/config')['library.loan-days'] == new_days
    print(f'ISOLATION: updating {other_namespace} did not change the running {namespace} service')
    assert fingerprint() == containers_before
    loan_container = next(v for k, v in containers_before.items() if 'loan-service' in k)
    print(f'NO RESTART: loan container={loan_container[0][:12]} startedAt={loan_container[2]}')
    print('NO REBUILD: all 5 application container IDs, image IDs and start times unchanged')
finally:
    admin.publish(namespace, 'loan-service.yaml', original, group)
    admin.publish(other_namespace, 'loan-service.yaml', other_original, group)
    wait_days(old_days)
    for loan_id in loans:
        request('/api/loans/' + str(loan_id) + '/return', {})
    print(f'RESTORED loan-days={old_days}; demo loans returned')

print('ALL CONFIG CHECKS PASSED')
PYTHON
