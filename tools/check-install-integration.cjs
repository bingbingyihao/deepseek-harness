/**
 * auto_install.sh + harness-https-helper.sh 的集成校验
 *
 * 本机无 bash，无法 bash -n，做定向结构检查：
 *   1. 两个文件的花括号/heredoc 是否平衡
 *   2. 关键函数与调用点是否齐全、顺序是否正确
 *   3. 共存保护措施是否落实
 */
const fs = require('fs');

let failed = 0;
const ok = (m) => console.log('[OK]   ' + m);
const fail = (m) => { console.log('[FAIL] ' + m); failed++; };

function braceBalance(file) {
  const lines = fs.readFileSync(file, 'utf8').split('\n');
  let depth = 0, inH = false, end = null;
  for (const raw of lines) {
    if (inH) { if (raw.trim() === end) { inH = false; end = null; } continue; }
    const hm = raw.match(/<<-?\s*'?([A-Za-z_][A-Za-z0-9_]*)'?/);
    if (hm) { inH = true; end = hm[1]; continue; }
    let out = '', q = null;
    for (let k = 0; k < raw.length; k++) {
      const ch = raw[k];
      if (q) { if (ch === q) q = null; out += ch; continue; }
      if (ch === "'" || ch === '"') { q = ch; out += ch; continue; }
      if (ch === '#' && (k === 0 || /\s/.test(raw[k - 1]))) break;
      out += ch;
    }
    for (const ch of out) { if (ch === '{') depth++; else if (ch === '}') depth--; }
  }
  return depth;
}

// ---------- 文件级检查 ----------
for (const f of ['install/auto_install.sh', 'install/harness-https-helper.sh']) {
  const d = braceBalance(f);
  if (d === 0) ok(`${f} 花括号平衡`);
  else fail(`${f} 花括号不平衡（差值 ${d}）`);
}

const main = fs.readFileSync('install/auto_install.sh', 'utf8');
const helper = fs.readFileSync('install/harness-https-helper.sh', 'utf8');

// ---------- 主脚本：新参数 ----------
for (const flag of ['--https)', '--https-port)', '--ssl-cert)', '--ssl-key)', '--ssl-cn)', '--domain)']) {
  if (main.includes(flag)) ok(`参数已解析：${flag}`);
  else fail(`参数未解析：${flag}`);
}

// ---------- 主脚本：变量声明 ----------
for (const v of ['HTTPS_MODE=', 'HTTPS_PORT=', 'SSL_CERT_FILE=', 'HELPER_SH=', 'DOMAIN_LIST=', 'CORS_ORIGINS=', 'ALLOWED_HOSTS=']) {
  if (main.includes(v)) ok(`变量已声明：${v}`);
  else fail(`变量未声明：${v}`);
}

// ---------- 主脚本：CORS 注入 ----------
if (/export HARNESS_CORS_ALLOWED_ORIGINS=/.test(main)) ok('后端注入 HARNESS_CORS_ALLOWED_ORIGINS');
else fail('未注入 CORS 白名单（登录会点不动）');
if (/export HARNESS_ALLOWED_HOSTS=/.test(main)) ok('后端注入 HARNESS_ALLOWED_HOSTS');
else fail('未注入 Host 白名单');

// ---------- 主脚本：调用顺序 ----------
const iCompute = main.indexOf('    compute_access_lists');
const iStartBackend = main.indexOf('start_backend "$root" "$jar"');
if (iCompute === -1) fail('compute_access_lists 未被调用');
else if (iCompute < iStartBackend) ok('compute_access_lists 在 start_backend 之前');
else fail('compute_access_lists 在 start_backend 之后（白名单不生效）');

// ---------- 主脚本：预检与 gateway 接入 ----------
if (main.includes('preflight --http-port')) ok('已接入冲突预检');
else fail('未接入冲突预检');
if (/bash "\$HELPER_SH" gateway/.test(main)) ok('已接入 Nginx gateway');
else fail('未接入 Nginx gateway');
if (main.includes('bash "$HELPER_SH" cert')) ok('已接入证书生成');
else fail('未接入证书生成');

// ---------- 共存保护（最关键） ----------
const guards = [
  ['helper 不用 server_name _', !/server_name\s+_\s*;/.test(helper)],
  ['helper 只 reload 不 restart', /systemctl reload nginx/.test(helper) && !/systemctl restart nginx/.test(helper)],
  ['helper 不 mv 别人的 default.conf', !/mv\s+\/etc\/nginx\/conf\.d\/default\.conf/.test(helper)],
  ['主脚本不再碰 default.conf', !/mv\s+\/etc\/nginx\/conf\.d\/default\.conf/.test(main)],
  ['helper 端口被占则停手', /已被其他程序占用/.test(helper)],
  ['helper 校验失败自动回滚', /\.broken/.test(helper)],
];
for (const [desc, pass] of guards) {
  if (pass) ok(`共存保护：${desc}`);
  else fail(`共存保护缺失：${desc}`);
}

console.log('\n结果：' + (failed === 0 ? 'PASS' : `FAIL（${failed} 项）`));
process.exit(failed === 0 ? 0 : 1);