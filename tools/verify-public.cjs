/**
 * 公网登录验证（Windows 本机执行）
 *
 * 为什么单独写脚本：PowerShell/cmd 对内联 JSON 的引号转义很容易出错，
 * 之前几次 500 都是因为 `{"username":...}` 的引号被吃掉变成了非法 JSON，
 * 结果把「测试命令写错」误判成「程序有 bug」。用文件承载 body 最稳。
 */
const https = require('https');
const fs = require('fs');
const os = require('os');
const path = require('path');

const HOST = process.argv[2] || '47.111.26.87';
const PORT = parseInt(process.argv[3] || '443', 10);
const ORIGIN = `https://${HOST}${PORT === 443 ? '' : ':' + PORT}`;

const payload = JSON.stringify({ username: 'admin', password: 'admin123' });
// 把 body 落到临时文件，避免任何 shell 转义问题
const tmp = path.join(os.tmpdir(), 'harness-login.json');
fs.writeFileSync(tmp, payload, 'utf8');
console.log('请求体:', payload);

function post(pathname, body, origin) {
  return new Promise((resolve) => {
    const req = https.request(
      {
        host: HOST,
        port: PORT,
        path: pathname,
        method: 'POST',
        rejectUnauthorized: false,
        timeout: 25000,
        headers: {
          'Content-Type': 'application/json',
          'Content-Length': Buffer.byteLength(body),
          ...(origin ? { Origin: origin } : {}),
        },
      },
      (res) => {
        let d = '';
        res.on('data', (c) => (d += c));
        res.on('end', () =>
          resolve({ status: res.statusCode, allowOrigin: res.headers['access-control-allow-origin'] || '(none)', body: d })
        );
      }
    );
    req.on('error', (e) => resolve({ status: 0, error: e.message }));
    req.on('timeout', () => {
      req.destroy();
      resolve({ status: 0, error: 'TIMEOUT' });
    });
    req.write(body);
    req.end();
  });
}

(async () => {
  console.log(`\n目标: https://${HOST}:${PORT}  Origin: ${ORIGIN}`);

  // 1) 首页
  const home = await new Promise((resolve) => {
    https
      .get({ host: HOST, port: PORT, path: '/', rejectUnauthorized: false, timeout: 25000 }, (res) => {
        let d = '';
        res.on('data', (c) => (d += c));
        res.on('end', () => resolve({ status: res.statusCode, len: d.length }));
      })
      .on('error', (e) => resolve({ status: 0, error: e.message }));
  });
  console.log(`[1] 首页: HTTP ${home.status}${home.len ? ' 大小=' + home.len + 'B' : ''}${home.error ? ' ' + home.error : ''}`);

  // 2) 合法 Origin 登录
  const okLogin = await post('/api/v1/auth/login', payload, ORIGIN);
  let code = '?';
  try { code = JSON.parse(okLogin.body).code; } catch (e) {}
  console.log(`[2] 登录(合法Origin): HTTP ${okLogin.status}  Allow-Origin=${okLogin.allowOrigin}  code=${code}`);

  // 3) 非法 Origin 应被拒
  const badLogin = await post('/api/v1/auth/login', payload, 'https://evil.example.com');
  let badMsg = '';
  try { badMsg = JSON.parse(badLogin.body).message; } catch (e) { badMsg = badLogin.body.slice(0, 80); }
  console.log(`[3] 登录(非法Origin): HTTP ${badLogin.status}  ${badMsg}`);

  console.log('\n结论: ' + (
    home.status === 200 && okLogin.status === 200 && code === 0 && badLogin.status === 403
      ? 'PASS — 公网 HTTPS + 跨域登录 + Origin 防护 全部正常'
      : 'FAIL — 见上面各项'
  ));
})();