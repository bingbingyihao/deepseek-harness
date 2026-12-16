"""校验 application.yml 的双文档结构：公共配置与 MySQL 专属配置是否正确分离。

修复「H2 配置被 MySQL 覆盖」的关键，就是让 spring.datasource 只出现在
on-profile: mysql 的文档里。若它又回到第一个文档，bug 会复现。

注意：控制台可能是 GBK，输出只用 ASCII 标记 [OK]/[FAIL]，避免 UnicodeEncodeError。
"""
import io
import sys

import yaml

PATH = 'backend/src/main/resources/application.yml'

with io.open(PATH, encoding='utf-8') as f:
    docs = list(yaml.safe_load_all(f.read()))

ok = True
print('docs: %d' % len(docs))

main = docs[0]['spring']
print('[doc0] spring keys: %s' % sorted(main.keys()))

if 'datasource' in main:
    print('[FAIL] public doc still has spring.datasource -> H2 will be overridden')
    ok = False
else:
    print('[OK] public doc has no datasource')

for key in ('jackson', 'servlet'):
    if key in main:
        print('[OK] public doc keeps spring.%s' % key)
    else:
        print('[FAIL] missing spring.%s' % key)
        ok = False

for top in ('mybatis-plus', 'deepseek', 'harness', 'logging', 'server'):
    if top in docs[0]:
        print('[OK] top-level %s present' % top)
    else:
        print('[FAIL] top-level %s missing' % top)
        ok = False

if len(docs) >= 2:
    sec = docs[1]['spring']
    prof = sec.get('config', {}).get('activate', {}).get('on-profile')
    print('[doc1] on-profile = %s' % prof)
    if prof == 'mysql':
        print('[OK] MySQL datasource scoped to mysql profile')
    else:
        print('[FAIL] on-profile is not mysql')
        ok = False
    ds = sec.get('datasource', {})
    print('  url: %s' % str(ds.get('url', ''))[:60])
    print('  pool: %s' % ds.get('hikari', {}).get('pool-name'))
else:
    print('[FAIL] only 1 doc, MySQL section missing')
    ok = False

print()
print('RESULT: %s' % ('PASS' if ok else 'FAIL'))
sys.exit(0 if ok else 1)