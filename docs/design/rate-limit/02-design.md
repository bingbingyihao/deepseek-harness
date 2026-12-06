# 限流（Redis 令牌桶）—— 设计

> 分支：`feat/rate-limit`

## 一、组件全景

```
                     ┌──────────────────────────────────┐
 请求 ──► LocalAccessFilter ──► AuthFilter ──► RateLimitInterceptor ──► Controller
                     │                │                    │
              部署层防线        登录态/角色          限流（本分支新增）
                                                         │
                                                  RateLimiter (接口)
                                                         │
                                            ┌────────────┴────────────┐
                                     RedisTokenBucket           InMemoryFallback
                                     （主用，跨实例）            （Redis 不可用时的降级）
```

三个新组件：

| 组件 | 职责 |
| --- | --- |
| `rate/RateLimitRule` | 一条限额规则：key 前缀、容量、补充速率、每次消耗几枚 |
| `rate/RateLimiter` | 接口：`tryAcquire(rule, keySuffix)` 返回「是否放行 + 还需等多久」 |
| `rate/RedisTokenBucketLimiter` | 令牌桶实现，Lua 脚本保证原子 |
| `rate/RateLimitInterceptor` | 挂在 `/api/**` 上，按路径匹配规则、取 key、判定、写响应头 |
| `rate/LoginAttemptGuard` | 登录专用：失败计数 + 锁定（因为登录的限流不能只看「请求次数」） |

## 二、令牌桶算法（Lua 脚本）

### 2.1 数据结构

每个桶是一个 Hash，两个字段：

```
rl:{<scope>}:{<key>}  →  { tokens: <float>, ts: <毫秒时间戳> }
```

### 2.2 脚本逻辑

```lua
-- KEYS[1] = 桶 key
-- ARGV[1] = 容量 capacity
-- ARGV[2] = 每毫秒补充的令牌数（refillPerMs）
-- ARGV[3] = 本次消耗 cost
-- ARGV[4] = 当前毫秒时间戳 now
-- ARGV[5] = TTL 毫秒（桶空后回满所需时间 × 2，兜底清理）

local capacity    = tonumber(ARGV[1])
local refillPerMs = tonumber(ARGV[2])
local cost        = tonumber(ARGV[3])
local now         = tonumber(ARGV[4])
local ttlMs       = tonumber(ARGV[5])

local bucket = redis.call('HMGET', KEYS[1], 'tokens', 'ts')
local tokens = tonumber(bucket[1])
local ts     = tonumber(bucket[2])

-- 首次访问：直接给满桶
if tokens == nil or ts == nil then
  tokens = capacity
  ts = now
end

-- 按经过的时间补充令牌（不能超过容量）
local elapsed = now - ts
if elapsed > 0 then
  tokens = math.min(capacity, tokens + elapsed * refillPerMs)
  ts = now
end

local allowed = 0
if tokens >= cost then
  tokens = tokens - cost
  allowed = 1
end

redis.call('HMSET', KEYS[1], 'tokens', tokens, 'ts', ts)
redis.call('PEXPIRE', KEYS[1], ttlMs)

-- 剩余令牌向下取整后返回，避免把小数暴露给调用方
return { allowed, math.floor(tokens) }
```

### 2.3 为什么用 `ts` 自己算而不是靠 `PEXPIRE` 做窗口

如果用「key 过期 = 窗口重置」，会出现这种情况：桶被消耗到 0，然后 15 分钟后 key 过期，
**下一次请求直接拿到一个满桶**——这在语义上是「窗口边界」，但会带来两个问题：

1. 攻击者可以卡着过期时间点做「双倍突发」；
2. 若要精确控制「多久能拿到 1 枚」，得让过期时间 = 1/速率（毫秒级），频繁过期反而更贵。

用 `ts` 自己算，任何时刻都是精确的连续速率；`PEXPIRE` 只用来**兜底清理不再使用的 key**，
给的值是「从空到满所需时间 × 2」，保证 key 在桶自然回满后还能再活一段（避免刚回满就被删）。

### 2.4 TTL 的计算

```
回满耗时 = capacity / refillPerMs   （毫秒）
TTL     = 回满耗时 × 2
```

例：容量 10、15 分钟补满 → 回满耗时 900000ms → TTL 1800000ms（30 分钟）。
一个 IP 停手 30 分钟后 key 自动消失，不会永久堆积。

## 三、规则表

规则在代码里声明式定义（**不写进 yml**，因为限额与代码里的语义强绑定；
只有「开关」和「倍数」进配置）。

| 规则 ID | 路径 | key | 容量 | 补充速率 | 说明 |
| --- | --- | --- | --- | --- | --- |
| `login:ip` | `POST /auth/login` | 客户端 IP | 10 | 10 / 15min | 失败才扣（见第四节） |
| `login:account` | `POST /auth/login` | 用户名（小写） | 5 | 5 / 15min | 失败才扣 |
| `password:account` | `POST /auth/change-password` | 用户 id | 5 | 5 / 15min | 失败才扣 |
| `chat:user` | `POST /sessions/*/messages` | 用户 id | 3 | 3 / 10min | **并发语义**（见 3.2） |
| `sse:user` | 所有 SSE 路径 | 用户 id | 20 | 20 / 1min | **连接计数**（见 3.3） |

### 3.1 为什么登录按「失败」扣而不是「请求」

按请求扣的问题：正常人一天登录 3~5 次，一旦限额调到 10 次就会误伤；
而攻击者只要成功一次就再也不需要登录了。所以正确语义是「**失败次数**」。
实现上不是拦截器一刀切，而是 `LoginAttemptGuard`：

1. 请求进来先查 `login:ip` 与 `login:account` **当前是否已经耗尽**（只读，不扣）；
2. 耗尽 → 直接 429，**不进入 BCrypt**；
3. 未耗尽 → 走正常登录；
4. 登录**失败** → 各扣 1 枚；
5. 登录**成功** → 把该账号的桶重置为满（避免「忘了口令试了几次，改完密码却被锁」）。

第 5 点很重要：成功即清零，否则用户改好口令后仍被旧计数锁 15 分钟。

### 3.2 `chat:user` 为什么是并发而不是速率

用户发一条消息，agent 可能跑 5 分钟，中间不会发第二条。
用「3 次 / 10 分钟」限速率会把「连续追问 4 个短问题」这种正常用法拦掉。

因此真正的约束是「**同时有几个任务在跑**」。实现：

- 不改现有 `Semaphore`（它限的是全局 16）；
- 增加「按用户计数」：`POST /messages` 成功开流时 +1，任务结束时 -1（`finally` 里释放）；
- 计数放 Redis 的 Hash（`rl:chat-running`，field = userId），带 TTL 兜底
  （万一漏了释放，靠 TTL 恢复，不至于把用户永久锁死）。

**TTL 兜底为什么必要**：`-1` 只在正常结束路径执行；进程被 kill -9 时不会执行。
如果没有 TTL，一个用户的计数会永久偏高，最后永远无法发起对话。

### 3.3 `sse:user` 是连接计数

同上，但更简单：进 SSE 接口时 `INCR`，连接关闭回调里 `DECR`，同样带 TTL 兜底。

**注意**：SSE 的关闭回调（`onCompletion` / `onTimeout` / `onError`）三条路径都要 DECR，
否则「浏览器直接关页面」这条最常见的路径不会释放。

## 四、Redis 不可用时的降级

这是本分支最重要的决策，写死在代码里而不是「出问题再想」：

| 范围 | 策略 | 用户看到 |
| --- | --- | --- |
| 登录 / 改密 | **fail-closed** | 503「限流服务暂时不可用，请稍后重试」 |
| 其余接口 | **fail-open** | 正常返回，日志 WARN（带限频，避免刷屏） |

理由见 requirements 3.4。补充实现细节：

- 降级不是「异常往上抛」，而是 `RedisTokenBucketLimiter` 内部捕获 `RedisConnectionFailureException`，
  按 `rule.failClosed` 决定返回「拒绝」还是「放行」；
- WARN 日志限频：同一个原因 60 秒内只打一条，否则 Redis 挂掉时日志会被打爆；
- **不自动切换**到 `InMemoryFallback`：进程内降级会让「重启清零」的问题偷偷回来，
  而且会让排查变难（限额行为时有时无）。宁可明确 fail-open + 日志。

> 图上画了 `InMemoryFallback`，但实际策略是「不启用进程内兜底」。
> 这里留一个接口实现是为了**单测能脱离 Redis 跑**，生产配置里不接它。

## 五、Key 的构造与隔离

```
rl:{rule.id}:{suffix}
```

- `rule.id` 前缀保证不同规则的桶互不干扰；
- `suffix` 由拦截器按规则决定：IP / 用户名小写 / 用户 id；
- **用户名必须 `toLowerCase` + trim**：库的排序规则大小写不敏感，
  若按原样做 key，`Admin` 与 `admin` 会变成两个桶，等于绕过限额 5 次。

## 六、取客户端 IP（一个必须踩对的坑）

部署在 nginx 后面时，`request.getRemoteAddr()` 永远是 nginx 的地址。
按 IP 限流会退化成「全站共用一个桶」——第一个攻击者就能把正常用户全锁死。

必须读 `X-Forwarded-For`，但**这个头客户端可以随意伪造**，所以：

```
harness.trust-forwarded-for = false（默认）
```

- `false`：只用 `getRemoteAddr()`。适用于「后端直连」和「不保证前面有可信反代」的情况；
- `true`：取 XFF 的**最后一跳**（由可信反代追加的那一个），而不是第一个（客户端可控）。

> 为什么是最后一跳：nginx 的 `proxy_set_header X-Forwarded-For $proxy_add_x_forwarded_for`
> 是把客户端声称的值**追加**在后面。所以 `X-Forwarded-For: 1.2.3.4, 真实IP`，
> 取第一个等于取客户端自己写的那一个——攻击者每次换个假 IP 就绕过限额了。

docker-compose 部署时由 nginx 反代，应设 `HARNESS_TRUST_FORWARDED_FOR=true`。
本项目的 `docker/nginx/default.conf.template` 已经设了 `X-Real-IP` 与 `X-Forwarded-For`，
但**反代本身对外暴露**，所以仍要看部署方是否真的把 nginx 放在可信位置。
默认 `false` 是安全的一侧：会退化成「共用桶」，但不会被伪造头绕过。

## 七、与现有代码的接入点

| 位置 | 改动 |
| --- | --- |
| `pom.xml` | 加 `spring-boot-starter-data-redis` |
| `application.yml` | `spring.data.redis.*`、`harness.rate-limit.*` |
| `HarnessProperties` | 新增限流相关配置项 |
| `AuthController#login` | 改为 `LoginAttemptGuard` 包裹：先查锁定 → 认证 → 记失败/清零 |
| `UserService#authenticate` | **不改**。限流在 Controller/Guard 层，不动服务层（便于单测与复用） |
| `AuthController#changePassword` | 失败也计入 `password:account` |
| `MessageController#send` | 开流前查 `chat:user` 计数，成功后 +1，注册释放回调 |
| `MessageController#resume` / `TeamController#events` / `eventsAll` | 连接计数 +1，三条关闭回调都 -1 |
| `WebMvcConfig` | 注册 `RateLimitInterceptor`（与 `AuthGuardInterceptor` 顺序：限流在后） |
| `SecurityStartupWarnings` | 启动时打印生效的限流配置；Redis 不可达时 ERROR |

## 八、拦截器顺序

```
LocalAccessFilter (HIGHEST)
  → AuthFilter (HIGHEST+10)
    → AuthGuardInterceptor   ← 已有，兜「到业务层没身份」
      → RateLimitInterceptor ← 新增，此时身份已确定，才能按 userId 限流
```

**限流必须在鉴权之后**：否则还没认出用户，就只能按 IP 限流，
而 IP 在 NAT/公司网络下是共享的，会误伤。登录接口是唯一例外（它本来就没有身份），
由 `LoginAttemptGuard` 在 Controller 里单独处理。

## 九、响应头

被限流时除了 429 状态码，带上标准头让客户端能自己退避：

```
Retry-After: <秒>
X-RateLimit-Limit: <容量>
X-RateLimit-Remaining: <剩余令牌>
```

`Retry-After` 由 Lua 返回的剩余令牌数反算：`(cost - tokens) / refillPerMs`。

## 十、配置项

```yaml
harness:
  rate-limit:
    # 总开关。关掉后所有规则放行（仅用于排障，启动时打 WARN）
    enabled: true
    # 倍数：把代码里声明的容量与速率统一放大/缩小，便于按机器规格调参
    multiplier: 1.0
    # Redis 不可用时，非登录接口是否放行
    fail-open-when-redis-down: true
    # 是否信任 X-Forwarded-For（只在前面确实有可信反代时打开）
    trust-forwarded-for: false
    # key 总数告警阈值
    key-count-warn-threshold: 100000

spring:
  data:
    redis:
      host: ${REDIS_HOST:127.0.0.1}
      port: ${REDIS_PORT:6379}
      password: ${REDIS_PASSWORD:}
      database: ${REDIS_DATABASE:0}
      timeout: 2s
```

**`multiplier` 为什么存在**：容量与速率与「什么算滥用」强绑定，写死在代码里更可读；
但机器规格差异（4 核 vs 32 核）需要微调，给它一个全局倍数比逐条改代码更实际。

## 十一、单测

| 测试类 | 覆盖 |
| --- | --- |
| `TokenBucketScriptTest` | 用**内存模拟**验证 Lua 逻辑的数学正确性（补充、封顶、扣减、不足拒绝） |
| `RateLimitRuleTest` | 规则表自检：容量/速率>0、key 前缀唯一、路径匹配不重叠 |
| `ClientIpResolverTest` | XFF 解析：关闭时不读、开启时取最后一跳、伪造前缀无效、IPv6、端口剥离 |
| `LoginAttemptGuardTest` | 成功清零、失败累计、锁定后拒绝、换 IP 不解除账号锁 |
| `RateLimitInterceptorTest` | 路径匹配、超限 429 + Retry-After、非限流路径放行、Redis 挂时按规则降级 |

**为什么要单测数学而不只做集成测试**：令牌桶的 bug 通常是「差一」或「时区/毫秒算错」，
这类问题在黑盒测试里表现为偶发。用纯函数形式的脚本逻辑单测能稳定复现。

Redis 集成测试：`RedisTokenBucketLimiterIT`，用真实 Redis（读 `REDIS_HOST`），
`@Disabled` 默认跳过，需要时手动开——避免 CI 环境没有 Redis 就红一片。

## 十二、风险与回滚

| 风险 | 缓解 |
| --- | --- |
| 误伤正常用户（限额太紧） | 默认值给宽松；`multiplier` 可整体放宽；`enabled: false` 一键关闭 |
| Redis 成为单点 | 登录 fail-closed 是有意的（暴露问题）；其余 fail-open 保业务 |
| IP 取错导致全站共用桶 | 默认不信任 XFF；启动时打印「当前 IP 判定策略」到日志 |
| key 无限增长 | 每个 key 有 TTL；总数超阈值打 WARN |
| 并发计数泄漏锁死用户 | 计数带 TTL 兜底；释放写在 `finally` + 三条 SSE 关闭回调 |

回滚：新增文件为主，改动点集中在 5 个既有文件；`git revert` 单个提交即可。
关掉限流只需 `HARNESS_RATE_LIMIT_ENABLED=false`，不必回滚代码。