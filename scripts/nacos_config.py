#!/usr/bin/env python3
"""Initialize and inspect this project's non-sensitive Nacos configuration."""
import argparse
import json
from pathlib import Path
import sys

from nacos_admin import NacosAdmin, settings

ROOT = Path(__file__).resolve().parents[1]


class NacosConfig(NacosAdmin):
    def namespaces(self):
        return self.call('/v3/admin/core/namespace/list')['data']

    def ensure_namespace(self, namespace):
        if not any(row['namespace'] == namespace for row in self.namespaces()):
            self.call('/v3/admin/core/namespace', form={
                'namespaceId': namespace, 'namespaceName': namespace,
                'namespaceDesc': 'Microservices course: configuration environment'})

    def configs(self, namespace, group='LIBRARY_GROUP'):
        return self.call('/v3/admin/cs/config/list', params={
            'namespaceId': namespace, 'groupName': group, 'dataId': '',
            'search': 'accurate', 'pageNo': 1, 'pageSize': 100})['data']['pageItems']

    def read_config(self, namespace, data_id, group='LIBRARY_GROUP'):
        return self.call('/v3/admin/cs/config', params={
            'namespaceId': namespace, 'groupName': group,
            'dataId': data_id})['data']['content']

    def publish(self, namespace, data_id, content, group='LIBRARY_GROUP'):
        result = self.call('/v3/admin/cs/config', form={
            'namespaceId': namespace, 'groupName': group, 'dataId': data_id,
            'content': content, 'type': 'yaml'})
        if result['data'] is not True:
            raise RuntimeError(f'Publish failed: {namespace}/{group}/{data_id}')

    def initialize_configs(self):
        for environment in ('dev', 'test', 'prod'):
            namespace = f'library-{environment}'
            self.ensure_namespace(namespace)
            existing = {item['dataId'] for item in self.configs(namespace)}
            for path in sorted((ROOT / 'config/nacos' / environment).glob('*.yaml')):
                if path.name not in existing:
                    self.publish(namespace, path.name, path.read_text())
                    action = 'CREATED'
                else:
                    action = 'KEPT'
                print(f'{action} {namespace} / LIBRARY_GROUP / {path.name}')


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('action', choices=['init', 'list', 'read', 'publish'])
    parser.add_argument('--namespace', default='library-dev')
    parser.add_argument('--group', default='LIBRARY_GROUP')
    parser.add_argument('--data-id', default='loan-service.yaml')
    parser.add_argument('--file', type=Path)
    args = parser.parse_args()
    admin = NacosConfig(settings())
    admin.login()
    if args.action == 'init':
        admin.initialize_configs()
    elif args.action == 'list':
        print(f'{"NAMESPACE":<16} {"DATA ID":<24} {"GROUP":<18} TYPE')
        for env in ('dev', 'test', 'prod'):
            namespace = f'library-{env}'
            for row in admin.configs(namespace):
                print(f'{namespace:<16} {row["dataId"]:<24} {row["groupName"]:<18} {row["type"]}')
    elif args.action == 'read':
        print(admin.read_config(args.namespace, args.data_id, args.group))
    else:
        if not args.file:
            parser.error('publish requires --file')
        admin.publish(args.namespace, args.data_id, args.file.read_text(), args.group)
        print(f'PUBLISHED {args.namespace} / {args.group} / {args.data_id}')


if __name__ == '__main__':
    try:
        main()
    except Exception as ex:
        print(f'ERROR: {ex}', file=sys.stderr)
        sys.exit(1)
