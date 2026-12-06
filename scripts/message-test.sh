#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")/.."
python3 -u - <<'PYTHON'
import json
import time
import uuid
import urllib.request
import subprocess

config = json.loads(subprocess.check_output(['docker', 'compose', 'config', '--format', 'json']))
port = next(p['published'] for p in config['services']['gateway-service']['ports'] if p['target'] == 8080)
base = f'http://127.0.0.1:{port}'
token = None

def request(path, body=None):
    headers = {'Content-Type': 'application/json'}
    if token:
        headers['Authorization'] = 'Bearer ' + token
    data = None if body is None else json.dumps(body).encode()
    with urllib.request.urlopen(urllib.request.Request(base + path, data=data, headers=headers), timeout=15) as response:
        return json.load(response)

login = request('/api/auth/login', {'username': 'admin', 'password': 'Admin@123456'})
token = login['accessToken']
reader = login['user']['id']
before = request(f'/api/readers/{reader}/reminders')
print(f'BEFORE readerId={reader} reminders={len(before)}')
book = request('/api/books', {
    'title': '异步消息实践', 'author': '王超浩', 'isbn': 'W11-' + uuid.uuid4().hex[:14]})
copy = next(c for c in request('/api/copies') if c['bookId'] == book['id'])
loan = request('/api/loans', {'readerId': reader, 'copyId': copy['id']})
try:
    print('BORROW ' + json.dumps(loan, ensure_ascii=False))
    for _ in range(30):
        after = request(f'/api/readers/{reader}/reminders')
        found = [r for r in after if r['loanId'] == loan['id']]
        if found:
            break
        time.sleep(1)
    assert len(found) == 1, 'Expected exactly one asynchronous reminder'
    assert found[0]['dueAt'] == loan['dueAt']
    assert found[0]['readerId'] == reader
    assert len(after) == len(before) + 1
    print('REMINDER ' + json.dumps(found[0], ensure_ascii=False))
    print(f'AFTER readerId={reader} reminders={len(after)}')
    print('ALL MESSAGE CHECKS PASSED')
finally:
    request(f'/api/loans/{loan["id"]}/return', {})
    print(f'RETURNED demo loanId={loan["id"]}')
PYTHON
