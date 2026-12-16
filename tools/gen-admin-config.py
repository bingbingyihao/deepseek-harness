"""从 mysqldump 输出中筛出 user_id=1（admin）的三条配置，生成可移植的 SQL。

为什么要筛：
  本地库里 user_id=1 是 admin、user_id=2 是另一个用户。
  目标服务器上只有 admin（id=1），所以只应迁 user_id=1 的行，
  否则会带出一个在服务器上并不存在的用户配置。

为什么要重写 id：
  目标库是全新的 H2，自增 id 从 1 开始；直接沿用原 id 可能冲突。
  这里去掉 id 列，让目标库自己分配。

为什么密钥不用处理：
  api_key / access_key / secret_key 存的是 AES-GCM 密文（v1: 前缀），
  主密钥 .secret.key 已单独同步到服务器，因此密文可以直接搬，无需解密。
"""
import io
import re

SRC = 'tools/_cfg.sql'
OUT = 'tools/_cfg_admin.sql'

with io.open(SRC, encoding='utf-8', errors='replace') as f:
    lines = f.readlines()

kept = []
for line in lines:
    if not line.startswith('INSERT INTO'):
        continue
    # 只保留 user_id=1 的行：VALUES 后第一个值是 id，第二个是 user_id
    # 注意 mysqldump 输出形如 VALUES (1,1,'deepseek',...)，逗号后没有空格
    m = re.search(r"VALUES\s*\((\d+),(\d+|NULL),", line)
    if not m:
        continue
    if m.group(2) != '1':
        continue
    kept.append(line)

# 去掉 id 列，让目标库自增
def strip_id(sql):
    # 去掉列定义里的第一个 `id`,
    sql = re.sub(r"\(\`id\`, ", "(", sql, count=1)
    # 去掉 VALUES 里的第一个值
    sql = re.sub(r"VALUES \(\d+,", "VALUES (", sql, count=1)
    return sql

out = [strip_id(s) for s in kept]

with io.open(OUT, 'w', encoding='utf-8', newline='\n') as f:
    f.write('-- 由 tools/gen-admin-config.py 生成：仅含 admin(user_id=1) 的配置行\n')
    f.write('-- 密钥为 AES-GCM 密文，解密依赖服务器上的 .secret.key\n')
    for s in out:
        f.write(s if s.endswith('\n') else s + '\n')

print('保留 %d 条（user_id=1）' % len(out))
for s in out:
    table = s.split('`')[1]
    # 只打印表名与关键的非敏感字段，绝不打印密钥
    print('  - %s' % table)