'use strict'

const { app } = require('electron')
const { spawn, execSync } = require('child_process')
const fs = require('fs')
const http = require('http')
const path = require('path')

/** 本机 java 可执行文件：优先 JAVA_HOME，否则依赖 PATH。 */
function javaExecutable() {
  if (process.env.JAVA_HOME) return path.join(process.env.JAVA_HOME, 'bin', 'java.exe')
  return 'java'
}

/**
 * 是否为 H2 兜底模式。
 *
 * <p>只认 settings.json 里的 dbType；缺失或非法值一律按 mysql 处理——
 * 这是历史行为，也是绝大多数用户的实际情况。写错类型时不该「莫名其妙换库」，
 * 而应该继续连 MySQL（连不上会有明确的错误页提示去改配置）。
 */
function isH2(settings) {
  return String((settings && settings.dbType) || 'mysql').trim().toLowerCase() === 'h2'
}

/**
 * H2 文件库路径：<userData>/db/harness.mv.db
 *
 * <p>为什么放在 userData 而不是安装目录：安装目录在 Program Files 下，
 * 普通用户没有写权限；而 userData（%APPDATA%\deepseek-harness）是每个用户
 * 独占且一定可写的，卸载时也能保留数据供重新安装后使用。
 *
 * <p>目录必须提前建好：H2 不会自动创建父目录，缺目录时报
 * 「Database ... not found, either pre-create it or allow remote creation」，
 * 那句话对用户毫无指导意义。
 */
function h2Url() {
  const dbDir = path.join(app.getPath('userData'), 'db')
  fs.mkdirSync(dbDir, { recursive: true })
  // 参数含义见 backend/src/main/resources/application-h2.yml：
  //   MODE=MySQL                       对齐 MySQL 语法（AUTO_INCREMENT 等）
  //   DATABASE_TO_LOWER=TRUE           否则 H2 折成大写表名，MyBatis 小写查不到
  //   CASE_INSENSITIVE_IDENTIFIERS     大小写混写也能命中
  //   NON_KEYWORDS=DAY                 把 DAY 从保留字降级：按天聚合用的是 `AS day`，
  //                                    不改这个参数会报 Syntax error "... AS [*]day"
  //   DB_CLOSE_ON_EXIT=FALSE           交给 JVM 正常关闭，避免 shutdown 顺序问题
  const file = path.join(dbDir, 'harness')
  return (
    `jdbc:h2:file:${file}` +
    ';MODE=MySQL;DATABASE_TO_LOWER=TRUE;CASE_INSENSITIVE_IDENTIFIERS=TRUE;NON_KEYWORDS=DAY;DB_CLOSE_ON_EXIT=FALSE'
  )
}

/**
 * MySQL 连接串。
 *
 * <p>注意 host 只允许主机名字符集（在 main.js 的 normalizeSettings 里已做校验），
 * 这里原样拼进去不会引入连接参数注入。
 */
function mysqlUrl(settings) {
  return (
    `jdbc:mysql://${settings.mysqlHost}:${settings.mysqlPort}/deepseek_harness` +
    '?createDatabaseIfNotExist=true&useUnicode=true&characterEncoding=utf8&useSSL=false' +
    '&allowPublicKeyRetrieval=true&serverTimezone=Asia/Shanghai'
  )
}

/**
 * 以“桌面模式参数”拉起 Spring Boot 后端：
 *  - 动态端口，且强制只监听回环地址（127.0.0.1），不暴露到局域网
 *  - 数据源由 settings.dbType 决定，两种模式：
 *      mysql（默认）→ 指向本机 MySQL，createDatabaseIfNotExist=true
 *                     （<b>库不存在才创建，已存在则原样沿用</b>），
 *                     建表脚本 classpath:schema.sql
 *      h2          → 内嵌 H2 文件库，落在 <userData>/db/harness.mv.db，
 *                     不需要任何外部数据库；建表脚本 classpath:schema-h2.sql
 *  - 两个建表脚本全部是 CREATE TABLE IF NOT EXISTS，<b>不含 DROP</b>，
 *    因此重启不会清空已有数据
 *  - apiKey 非空时通过环境变量 DEEPSEEK_API_KEY 注入（与现有读取机制一致）
 *  - localToken 非空时通过 HARNESS_TOKEN 注入：后端据此要求所有 /api 请求携带 X-Harness-Token
 *  - 数据库账号口令通过 SPRING_DATASOURCE_USERNAME/PASSWORD 环境变量注入，
 *    不拼进进程命令行，避免任务管理器等进程列表泄露明文口令
 */
function spawnBackend(jar, settings, backendPort, logFile, localToken) {
  fs.mkdirSync(path.dirname(logFile), { recursive: true })
  const logStream = fs.createWriteStream(logFile, { flags: 'a' })
  // 日志流/子进程的错误必须有人消费：磁盘满、杀软锁定、JAVA_HOME 失效等导致的
  // error 若无监听会触发 uncaughtException 直接崩掉主进程
  logStream.on('error', (e) => {
    console.error('[desktop] 后端日志写入失败:', e && e.message)
  })
  const h2 = isH2(settings)
  const args = [
    // JVM 参数必须放在 -jar 之前：-jar 之后的内容会被当作应用程序参数传给 main()，
    // 系统属性不会生效（此处的注释与 pom 中 spring-boot:run 的 jvmArguments 对应）
    '-Djdk.httpclient.keepalive.timeout=15',
    '-jar',
    jar,
    `--server.port=${backendPort}`,
    `--server.address=127.0.0.1`,
  ]
  if (h2) {
    args.push(`--spring.datasource.url=${h2Url()}`, '--spring.datasource.driver-class-name=org.h2.Driver')
    // H2 内嵌库的账号没有实际意义（访问控制由库文件的系统权限决定），
    // 用固定的 sa/空口令即可；不用 settings 里的 MySQL 账号，避免「选了 H2
    // 却因为 MySQL 口令为空而连不上」这种莫名其妙的现象。
    args.push('--spring.datasource.username=sa', '--spring.datasource.password=')
    args.push('--spring.sql.init.mode=always')
    args.push('--spring.sql.init.schema-locations=classpath:schema-h2.sql')
  } else {
    args.push(`--spring.datasource.url=${mysqlUrl(settings)}`)
    args.push('--spring.sql.init.mode=always')
    args.push('--spring.sql.init.schema-locations=classpath:schema.sql')
  }
  const env = { ...process.env }
  if (settings.apiKey) env.DEEPSEEK_API_KEY = settings.apiKey
  if (localToken) env.HARNESS_TOKEN = localToken
  if (h2) {
    // 【必须】把开关交给后端：这一个变量同时决定
    //   · spring.profiles.active=h2 → 加载 application-h2.yml
    //   · MybatisPlusConfig 的分页方言 → DbType.H2
    //   · DbStartupReport 打印「当前为 H2 兜底模式」
    // 只覆盖 datasource.url 而漏掉它，会出现「连着 H2、却按 MySQL 语法分页」的错配，
    // 表现是后台列表分页报语法错误——非常难查。
    env.HARNESS_DB_TYPE = 'h2'
    // 宿主环境里可能残留 SPRING_DATASOURCE_*（老部署/手工测试留下的），
    // 它们会覆盖 yml 里的 sa/空口令。命令行参数优先级更高、已经显式指定，
    // 但顺手删掉可以让子进程环境干净一些，避免排查时被误导。
    delete env.SPRING_DATASOURCE_USERNAME
    delete env.SPRING_DATASOURCE_PASSWORD
  } else {
    if (settings.mysqlUser) env.SPRING_DATASOURCE_USERNAME = settings.mysqlUser
    if (settings.mysqlPassword != null) env.SPRING_DATASOURCE_PASSWORD = settings.mysqlPassword
  }
  // 邮件（初始管理员凭据投递）：由设置界面填写，存 settings.json 后在此注入环境变量。
  // 优先级：settings.json 里填了就用它，否则回落到宿主环境变量（便于运维临时覆盖）。
  // 两者都没有 = 后端跳过发信，不影响启动。
  const MAIL_ENV = {
    HARNESS_MAIL_HOST: 'mailHost',
    HARNESS_MAIL_PORT: 'mailPort',
    HARNESS_MAIL_USERNAME: 'mailUsername',
    HARNESS_MAIL_PASSWORD: 'mailPassword',
    HARNESS_MAIL_TO: 'mailTo',
    HARNESS_MAIL_LOGIN_URL: 'mailLoginUrl',
  }
  for (const [envKey, settingKey] of Object.entries(MAIL_ENV)) {
    const v = settings[settingKey]
    if (v != null && String(v).trim() !== '') env[envKey] = String(v).trim()
  }
  // 布尔项单独处理：false 也是有意义的值（465/587 的 SSL 开关），不能按「非空」判断
  if (settings.mailSsl != null) env.HARNESS_MAIL_SSL = settings.mailSsl ? 'true' : 'false'
  if (settings.mailEnabled != null) env.HARNESS_MAIL_ENABLED = settings.mailEnabled ? 'true' : 'false'
  const child = spawn(javaExecutable(), args, { env, windowsHide: true, stdio: ['ignore', 'pipe', 'pipe'] })
  child.stdout.pipe(logStream)
  child.stderr.pipe(logStream)
  child._logStream = logStream
  child.on('error', (err) => {
    console.error('[desktop] 后端进程启动失败:', err && err.message)
  })
  return child
}

/** 终止后端进程（Windows 下连带结束其子进程树）。 */
function stopBackend(child) {
  if (!child || child.killed) return
  try {
    if (process.platform === 'win32' && child.pid) {
      // 必须先整树 taskkill 再处理根进程：根进程活着时 taskkill /T 才能枚举到整棵子树，
      // 若先 kill 掉根进程，其后启动的后台子进程（dev server / mvn / java 等）会变孤儿残留。
      // 用 execSync 同步等待完成，避免 Electron 退出时清理还没执行完。
      try {
        execSync(`taskkill /pid ${child.pid} /T /F`, { windowsHide: true, stdio: 'ignore' })
      } catch {
        // 进程可能已自行退出，taskkill 找不到 → 无需再处理
      }
    }
    try {
      child.kill()
    } catch {
      /* ignore */
    }
  } finally {
    // 先杀进程、最后再收日志流：避免后端还在写时提前 end 导致 EPIPE/error 无监听
    try {
      if (child._logStream) child._logStream.end()
    } catch {
      /* ignore */
    }
  }
}

/**
 * 探测后端是否就绪。
 *
 * <p><b>为什么探的是 /api/v1/auth/health 而不是 /api/v1/config</b>：
 * 登录功能上线后，/api/v1/config 不在 AuthFilter 的免登录白名单里，未登录一律 401。
 * 此前这里靠 {@code statusCode < 500} 把 401 也算「就绪」才勉强能用——
 * 那等于把「应用起来了」和「接口在拒绝我」混为一谈：后端若因别的原因持续 401/403，
 * 桌面端会认为它健康并继续加载界面，用户看到的是一串报错而不是明确提示。
 *
 * <p>/api/v1/auth/health 是专为探活准备的（只回一个固定串，不查库）。
 *
 * @param localToken 部署层令牌（HARNESS_TOKEN）。桌面端会把它注入后端进程，
 *     因此探活请求也必须带上同样的 X-Harness-Token——否则 LocalAccessFilter
 *     这一层就会把健康检查本身拦成 401。为空时不带该头（与后端未配令牌时一致）。
 */
function ping(port, localToken) {
  return new Promise((resolve) => {
    const headers = {}
    if (localToken) headers['X-Harness-Token'] = localToken
    const req = http.get(
      { host: '127.0.0.1', port, path: '/api/v1/auth/health', headers, timeout: 1500 },
      (res) => {
        res.resume()
        // 只要后端能被解析到并给出 HTTP 响应就算「进程已就绪」。
        // 仍然保留 < 500 的宽松判定而不是严格 200：探活是「等服务起来」，
        // 不该因为探活接口之外的偶发 4xx（如反向代理配错）让启动流程卡住；
        // 真正的健康判定由上面的专用接口承担。
        resolve(res.statusCode >= 200 && res.statusCode < 500)
      }
    )
    req.on('timeout', () => {
      req.destroy()
      resolve(false)
    })
    req.on('error', () => resolve(false))
  })
}

/**
 * 轮询后端就绪（GET /api/v1/auth/health 有响应即认为就绪），超时或进程退出视为失败。
 *
 * @param localToken 部署层令牌，透传给 {@link ping}（桌面端默认非空）
 */
async function waitBackendReady({ port, child, timeoutMs = 120000, localToken }) {
  const startedAt = Date.now()
  while (Date.now() - startedAt < timeoutMs) {
    if (child.exitCode !== null) return false
    if (await ping(port, localToken)) return true
    await new Promise((r) => setTimeout(r, 1000))
  }
  return false
}

module.exports = { spawnBackend, stopBackend, waitBackendReady, javaExecutable, isH2 }
