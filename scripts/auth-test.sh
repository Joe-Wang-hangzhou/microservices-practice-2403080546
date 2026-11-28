#!/usr/bin/env bash
set -euo pipefail
# Run from the repository root to verify API Gateway routing, JWT auth, RBAC, and anti-spoofing.
cd "$(dirname "$0")/.."
python3 -u - "$@" <<'PYTHON'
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
gateway_port = next(
    p['published'] for p in config['services']['gateway-service']['ports'] if p['target'] == 8080
)
gateway = os.getenv('GATEWAY_URL', f'http://127.0.0.1:{gateway_port}')

admin = NacosAdmin(config)
admin.login()
print(f'NACOS namespace={admin.namespace} group={admin.group}')


def registered(name):
    rows = admin.services()['pageItems']
    if not any(row['name'] == name and row['ipCount'] > 0 for row in rows):
        return []
    return admin.instances(name)


def wait_instances(name, min_healthy):
    for _ in range(60):
        instances = registered(name)
        healthy = [i for i in instances if i['healthy'] and i['enabled']]
        endpoints = {(i['ip'], i['port']) for i in healthy}
        if len(healthy) >= min_healthy and len(endpoints) >= min_healthy:
            print('NACOS ' + name + ' ' + json.dumps([
                {k: i[k] for k in ('ip', 'port', 'healthy', 'enabled')} for i in instances
            ]))
            return
        time.sleep(2)
    raise RuntimeError(f'Nacos registration did not converge: {name}, min_healthy={min_healthy}')


def mask_jwt(token):
    parts = token.split('.')
    if len(parts) == 3:
        return f'{parts[0]}.{parts[1]}.<redacted>'
    return '<redacted>'


def sanitize_for_log(data):
    if isinstance(data, dict):
        copy = dict(data)
        if 'accessToken' in copy and isinstance(copy['accessToken'], str):
            copy['accessToken'] = mask_jwt(copy['accessToken'])
        return copy
    if isinstance(data, list) and len(data) > 5:
        return data[:3] + [f'... ({len(data)} items total)']
    return data


def call(path, method='GET', body=None, headers=None, expected=200):
    req_headers = {'Content-Type': 'application/json'}
    if headers:
        req_headers.update(headers)
    raw = None if body is None else json.dumps(body).encode()
    req = urllib.request.Request(gateway + path, data=raw, method=method, headers=req_headers)
    try:
        with urllib.request.urlopen(req, timeout=10) as response:
            status = response.status
            resp_headers = {k.lower(): v for k, v in response.headers.items()}
            text = response.read().decode()
    except urllib.error.HTTPError as ex:
        status = ex.code
        resp_headers = {k.lower(): v for k, v in ex.headers.items()}
        text = ex.read().decode()
    parsed = json.loads(text) if text else None
    print(f'{method} {gateway}{path} -> HTTP {status}')
    if parsed is not None:
        print('  Response:', json.dumps(sanitize_for_log(parsed), ensure_ascii=False))
    assert status == expected, f'{method} {path}: expected {expected}, got {status}: {text}'
    return parsed, resp_headers


def wait_gateway_health():
    for _ in range(90):
        try:
            api_health, _ = call('/api/health', expected=200)
            act_health, _ = call('/actuator/health', expected=200)
            assert api_health['status'] == 'UP'
            assert act_health['status'] == 'UP'
            return
        except (OSError, AssertionError, KeyError):
            time.sleep(2)
    raise RuntimeError('Gateway did not become healthy: ' + gateway)


wait_instances('gateway-service', 1)
wait_instances('reader-service', 1)
wait_instances('book-service', 2)
wait_instances('loan-service', 1)
wait_gateway_health()

print('\n=== 1. 未登录访问受保护接口，应失败 (401) ===')
call('/api/books', expected=401)
call('/api/readers', expected=401)
call('/api/loans', expected=401)
call('/api/loans/my', expected=401)
call(
    '/api/books',
    headers={
        'X-Auth-Role': 'ADMIN',
        'X-Auth-User-Id': '1',
        'X-Internal-Token': 'forged-token',
    },
    expected=401,
)

print('\n=== 2. 登录获取 Token（含错误密码拒绝与新用户注册 BCrypt 存储） ===')
call('/api/auth/login', 'POST', {'username': 'admin', 'password': 'WrongPassword'}, expected=401)

admin_login, _ = call('/api/auth/login', 'POST', {'username': 'admin', 'password': 'Admin@123456'}, expected=200)
assert 'passwordHash' not in json.dumps(admin_login)
admin_token = admin_login['accessToken']
admin_id = admin_login['user']['id']
assert admin_login['user']['role'] == 'ADMIN'

reader_login, _ = call('/api/auth/login', 'POST', {'username': 'reader', 'password': 'Reader@123456'}, expected=200)
assert 'passwordHash' not in json.dumps(reader_login)
reader_token = reader_login['accessToken']
reader_id = reader_login['user']['id']
assert reader_login['user']['role'] == 'READER'

reg_username = 'w09_' + uuid.uuid4().hex[:8]
reg_password = 'Pass_' + uuid.uuid4().hex[:8]
reg_user, _ = call(
    '/api/auth/register',
    'POST',
    {'username': reg_username, 'password': reg_password, 'name': '第九周注册读者'},
    expected=201,
)
assert reg_user['role'] == 'READER'
assert 'passwordHash' not in json.dumps(reg_user)
reg_login, _ = call(
    '/api/auth/login',
    'POST',
    {'username': reg_username, 'password': reg_password},
    expected=200,
)
assert reg_login['user']['username'] == reg_username

admin_auth = {'Authorization': f'Bearer {admin_token}'}
reader_auth = {'Authorization': f'Bearer {reader_token}'}

print('\n=== 3. 携带有效 Token 访问受保护接口，应成功（覆盖 4 条网关路由与跨服务借还） ===')
me_resp, _ = call('/api/auth/me', headers=reader_auth, expected=200)
assert me_resp['username'] == 'reader'

isbn = 'W09-' + uuid.uuid4().hex[:10]
book_resp, _ = call(
    '/api/books',
    'POST',
    {'title': 'API网关与JWT认证实践', 'author': '王超浩', 'isbn': isbn},
    headers=admin_auth,
    expected=201,
)
copies, _ = call('/api/copies', headers=reader_auth, expected=200)
copy_id = next(c['id'] for c in copies if c['bookId'] == book_resp['id'])

call('/api/books', headers=reader_auth, expected=200)
call(f'/api/readers/{reader_id}', headers=reader_auth, expected=200)
call('/api/readers', headers=admin_auth, expected=200)

loan_resp, loan_headers = call(
    '/api/loans',
    'POST',
    {'readerId': reader_id, 'copyId': copy_id},
    headers=reader_auth,
    expected=201,
)
print('  X-Book-Service-Instance:', loan_headers.get('x-book-service-instance'))
my_loans, _ = call('/api/loans/my', headers=reader_auth, expected=200)
assert any(item['id'] == loan_resp['id'] for item in my_loans)

ret_resp, _ = call(f"/api/loans/{loan_resp['id']}/return", 'POST', headers=reader_auth, expected=200)
assert ret_resp['returnedAt'] is not None
call('/api/loans', headers=admin_auth, expected=200)

print('\n=== 4. 低权限 Token 越权、伪造头覆盖、篡改 Token 与防绕过校验，应失败 (403/401) ===')
call(
    '/api/books',
    'POST',
    {'title': '越权新增书目', 'author': '测试', 'isbn': 'DENY-' + uuid.uuid4().hex[:8]},
    headers=reader_auth,
    expected=403,
)
call(
    '/api/books',
    'POST',
    {'title': '伪造请求头越权', 'author': '测试', 'isbn': 'SPOOF-' + uuid.uuid4().hex[:8]},
    headers={
        'Authorization': f'Bearer {reader_token}',
        'X-Auth-Role': 'ADMIN',
        'X-Auth-User-Id': str(admin_id),
        'X-Internal-Token': 'forged-token',
    },
    expected=403,
)
call('/api/readers', headers=reader_auth, expected=403)
call('/api/readers', 'POST', {'name': '越权创建读者'}, headers=reader_auth, expected=403)
call('/api/loans', headers=reader_auth, expected=403)
call(f'/api/readers/{admin_id}', headers=reader_auth, expected=403)
call('/api/loans', 'POST', {'readerId': admin_id, 'copyId': copy_id}, headers=reader_auth, expected=403)

tampered_token = reader_token[:-4] + ('aaaa' if not reader_token.endswith('aaaa') else 'bbbb')
call('/api/books', headers={'Authorization': f'Bearer {tampered_token}'}, expected=401)

for svc in ('reader-service', 'book-service', 'book-service-2', 'loan-service'):
    assert 'ports' not in config['services'][svc], f'{svc} should not expose host ports'
print('PORT ISOLATION OK: downstream services expose no host ports')

for svc_url in (
    'http://reader-service:8080/api/readers',
    'http://book-service:8080/api/books',
    'http://loan-service:8080/api/loans',
):
    code = subprocess.check_output(
        [
            'docker', 'compose', 'exec', '-T', 'nacos',
            'curl', '-s', '-o', '/dev/null', '-w', '%{http_code}',
            '-H', 'X-Auth-Role: ADMIN',
            '-H', 'X-Auth-User-Id: 1',
            svc_url,
        ],
        text=True,
    ).strip()
    print(f'DIRECT BYPASS {svc_url} (spoofed headers, no internal token) -> HTTP {code}')
    assert code == '403', f'Expected 403 on direct bypass to {svc_url}, got {code}'

print('\nALL AUTH & GATEWAY CHECKS PASSED')
PYTHON
