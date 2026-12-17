/**
 * 校验 install/harness-https-helper.sh 的结构完整性
 *
 * 本机没有 bash，无法 bash -n，所以做定向结构检查。
 */
const fs = require('fs');

const p = 'install/harness-https-helper.sh';
const src = fs.readFileSync(p, 'utf8');
let failed = 0;
const ok = (m) => console.log('[OK]   ' + m);
const fail = (m) => { console.log('[FAIL] ' + m); failed++; };

// 1. shebang
if (src.startsWith('#!/usr/bin/env bash')) ok('shebang 正确');
else fail('缺少 shebang');

// 2. 四个子命令函数
for (const fn of ['cmd_preflight', 'cmd_cert', 'cmd_gateway', 'cmd_cleanup']) {
  if (new RegExp('^' + fn + '\\(\\)\\s*\\{', 'm').test(src)) ok(`函数存在：${fn}`);
  else fail(`函数缺失：${fn}`);
}

// 3. 入口分派
for (const sub of ['preflight', 'cert', 'gateway', 'cleanup']) {
  if (new RegExp('^\\s*' + sub + '\\)', 'm').test(src)) ok(`入口分派存在：${sub}`);
  else fail(`入口分派缺失：${sub}`);
}

// 4. 关键的共存保护措施必须存在
const guards = [
  ['不用 server_name _', /server_name\s+_\s*;/, false], // 不应出现
  ['只用 reload 不 restart', /systemctl reload nginx/, true],
  ['不回滚别人的配置（不 mv default.conf）', /mv\s+\/etc\/nginx\/conf\.d\/default\.conf/, false],
  ['配置校验失败自动回滚', /\.broken/, true],
  ['端口占用检测', /port_owner/, true],
  ['server_name 用真实主机', /server_name \$\{?server_names/, true],
];
for (const [desc, re, want] of guards) {
  const hit = re.test(src);
  if (hit === want) ok(`${desc}：符合`);
  else fail(`${desc}：不符合（期望 ${want ? '存在' : '不存在'}）`);
}

// 5. 花括号平衡
let depth = 0;
let inHeredoc = false;
let end = null;
for (const raw of src.split('\n')) {
  if (inHeredoc) {
    if (raw.trim() === end) { inHeredoc = false; end = null; }
    continue;
  }
  const hm = raw.match(/<<-?\s*'?([A-Za-z_][A-Za-z0-9_]*)'?/);
  if (hm) { inHeredoc = true; end = hm[1]; continue; }

  let out = '';
  let q = null;
  for (let k = 0; k < raw.length; k++) {
    const ch = raw[k];
    if (q) { if (ch === q) q = null; out += ch; continue; }
    if (ch === "'" || ch === '"') { q = ch; out += ch; continue; }
    if (ch === '#' && (k === 0 || /\s/.test(raw[k - 1]))) break;
    out += ch;
  }
  for (const ch of out) {
    if (ch === '{') depth++;
    else if (ch === '}') depth--;
  }
}
if (depth === 0) ok('花括号平衡');
else fail(`花括号不平衡（差值 ${depth}）`);

console.log('\n结果：' + (failed === 0 ? 'PASS' : `FAIL（${failed} 项）`));
process.exit(failed === 0 ? 0 : 1);