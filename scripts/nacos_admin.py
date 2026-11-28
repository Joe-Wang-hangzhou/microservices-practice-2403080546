#!/usr/bin/env python3
"""Local Nacos 3 initialization and read-only registration inspection (no secret output)."""
import argparse
import json
from pathlib import Path
import sys
import urllib.error
import urllib.parse
import urllib.request


def settings():
    # Compose resolves .env and environment overrides using its own parser.
    import subprocess
    result = subprocess.run(
        ['docker', 'compose', 'config', '--format', 'json'],
        cwd=Path(__file__).resolve().parents[1], capture_output=True, text=True, check=True)
    return json.loads(result.stdout)


class NacosAdmin:
    def __init__(self, config):
        self.env = config['services']['loan-service']['environment']
        ports = config['services']['nacos']['ports']
        port = next(p['published'] for p in ports if p['target'] == 8848)
        self.base = f'http://127.0.0.1:{port}/nacos'
        self.namespace = self.env.get('NACOS_NAMESPACE') or 'public'
        self.group = self.env['NACOS_GROUP']
        self.token = None

    def call(self, path, params=None, form=None):
        url = self.base + path
        if params:
            url += '?' + urllib.parse.urlencode(params)
        data = None if form is None else urllib.parse.urlencode(form).encode()
        headers = {'accessToken': self.token} if self.token else {}
        req = urllib.request.Request(url, data=data, headers=headers)
        try:
            with urllib.request.urlopen(req, timeout=10) as response:
                result = json.load(response)
        except urllib.error.HTTPError as ex:
            # Do not print login/init response bodies; they can contain credentials.
            raise RuntimeError(f'Nacos {path}: HTTP {ex.code}') from None
        if result.get('code', 0) != 0:
            raise RuntimeError(f'Nacos {path}: code {result["code"]}')
        return result

    def login(self):
        result = self.call('/v3/auth/user/login', form={
            'username': self.env['NACOS_USERNAME'], 'password': self.env['NACOS_PASSWORD']})
        self.token = result['accessToken']

    def initialize(self):
        self.call('/v3/auth/user/admin', form={'password': self.env['NACOS_PASSWORD']})
        self.login()
        print('Nacos administrator initialized; configured credentials verified (values hidden).')

    def services(self):
        return self.call('/v3/admin/ns/service/list', params={
            'pageNo': 1, 'pageSize': 100, 'namespaceId': self.namespace,
            'groupName': self.group})['data']

    def instances(self, name):
        return self.call('/v3/admin/ns/instance/list', params={
            'namespaceId': self.namespace, 'groupName': self.group,
            'serviceName': name})['data']


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('action', choices=['init', 'list'])
    args = parser.parse_args()
    admin = NacosAdmin(settings())
    if args.action == 'init':
        admin.initialize()
    else:
        admin.login()
        print(f'namespace={admin.namespace} group={admin.group}')
        print(json.dumps(admin.services(), ensure_ascii=False, indent=2))
        for name in ('gateway-service', 'reader-service', 'book-service', 'loan-service'):
            print(name, json.dumps(admin.instances(name), ensure_ascii=False))


if __name__ == '__main__':
    try:
        main()
    except Exception as ex:
        print(f'ERROR: {ex}', file=sys.stderr)
        sys.exit(1)
