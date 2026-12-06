# 登录态迁移 Redis —— 设计

> 分支：`feat/session-redis`

## 一、总体结构

```
登录                                    每次请求
 │                                        │
 ├─ 校验口令                              ├─ 验签（HMAC，纯 CPU，不碰 Redis）
 ├─ 生成 sid（随机 32 字节）              ├─ 取 sid
 ├─ TokenService.issue(..., sid)          ├─ SessionStore.find(sid)
 └─ SessionStore.create(sid, ...)   ──►   │     ├─ Redis 有 → 通过
                                         │     ├─ Redis 无 → 401（已登出/被踢）
                                         │     └─ Redis 不可用 → 503
                                         └─ 按需续期 TTL
```

关键点：**验签在查 Redis 之前**。伪造令牌连一次 Redis IO 都消耗不到，
既是性能考虑，也让「拿乱码令牌刷接口」不能放大成对 Redis 的压力。

## 二、Redis 数据结构

### 2.1 会话主键（String → Hash）

```
sess:{sid}  →  { userId, username, tokenVersion, createdAt, lastSeenAt, ua? }
TTL = auth-token-ttl-hours
```

用 Hash 而不是序列化整个对象：将来加字段（如 IP、设备名）不必改序列化格式，
也便于用 `HGET` 只读需要的字段。

### 2.2 用户会话索引（Set）

```
sess:user:{userId}  →  Set<sid>
TTL 同会话
```

存在的理由：**「按用户强制下线」需要能枚举该用户的所有会话**。
没有这个索引，就只能靠 `SCAN sess:*` 全库扫描——生产环境绝不可接受。

登出时同时 `SREM` 与 `DEL`；索引空了就顺手删掉，避免空 Set 堆积。

## 三、三类令牌与 sid

| scope | 签发入口 | 带 sid | 说明 |
| --- | --- | --- | --- |
| `session` | `/auth/login` | **是** | 主会话令牌，必须能在 Redis 查到会话 |
| `download` | `/auth/download-token` | **是** | 沿用发起人的 sid，同样受会话吊销影响 |
| 历史令牌（无 sid） | 升级前签发 | 否 | **一律按未登录处理** |

下载令牌必须带 sid，否则「登出后 60 秒内的下载链接仍然可用」——
这正是会话撤销要解决的问题，留个后门就白做了。

## 四、签名密钥：从「进程内随机」改为「持久化」

现状（`TokenService.resolveKey`）：没配 `harness.auth-token` 时用 `new SecureRandom()`，
重启即换密钥 → 全员掉线。

改为三级回落，**优先级从高到低**：

1. `harness.session-secret`（本分支新增，语义专一）
2. `harness.auth-token`（既有配置，保持向后兼容——已部署的环境不用改任何东西）
3. 数据目录下的密钥文件 `{data-dir}/.session.key`，首次启动生成并持久化

第 3 条复用 `CryptoService` 已经验证过的模式：文件存在就必须能读出，
**读不出就报错，绝不重新生成**（否则等价于悄悄把所有会话踢掉）。

> 为什么不直接用 `CryptoService` 的 `.secret.key`：那是「存储加密」主密钥，
> 与「会话签名」是不同的用途。混用会让「旋转其中一把」变成不可能——
> 换存储密钥不该导致全员掉线，反之亦然。**分开存，各管一件事。**

## 五、Redis 不可用时：严格拒绝（方案 B）

| 场景 | 行为 | 状态码 |
| --- | --- | --- |
| 验签失败 / 过期 | 未登录 | 401 |
| 验签通过但 Redis 里没有该 sid | 已登出或被吊销 | 401 |
| 验签通过、Redis 查询**失败** | 认证不可用 | **503** |

### 为什么是 503 而不是 401

这是本分支最容易做错的地方。两者的区别对用户和运维都很关键：

- **401** 意味着「你的登录无效了」→ 前端会清本地令牌、跳登录页、提示重新登录。
  Redis 抖动 3 秒，全员被踢出登录页，且他们的令牌其实是好的——**误导 + 集体重新登录**。
- **503** 意味着「服务暂时不可用」→ 前端保留令牌、提示稍后重试，恢复后自动继续。

所以：**「验证不通过」与「无法验证」必须是两种响应**。这与限流分支里
「Redis 挂了不能伪装成口令错误」是同一个原则。

前端需要相应处理：503 不清登录态（`utils/auth.js` 与 `api/index.js` 的心跳逻辑）。

## 六、续期策略

不续期的后果：用户每天登录一次都会在 7 天后被踢，哪怕天天在用。

做法（**只在必要时写 Redis**）：

```
剩余 TTL < TTL 的 1/3  →  EXPIRE sess:{sid} 满值，并 SREM/EXPIRE 索引
否则                   →  什么都不做
```

- 阈值取 1/3 而不是「每次请求都续」：后者等于每个请求都多一次写，
  在 SSE 心跳这类高频调用上会把 Redis 写放大几十倍；
- 用 Lua 把「判断 + 续期」做成原子，避免并发请求各续一次（结果无害但浪费）。

## 七、代码落点

| 文件 | 改动 |
| --- | --- |
| `business/session/SessionStore`（新） | 接口：`create` / `find` / `touch` / `revoke` / `revokeAllOfUser` |
| `business/session/RedisSessionStore`（新） | 实现，Lua 脚本保证续期原子 |
| `business/session/SessionRecord`（新） | 会话数据 record |
| `business/session/SessionSecretResolver`（新） | 签名密钥三级回落 + 密钥文件持久化 |
| `business/service/TokenService` | `issue` / `verify` 带 `sid`；密钥来源改走 resolver |
| `business/controller/AuthController` | 登录时创建会话；登出时吊销；下载令牌沿用 sid |
| `config/AuthFilter` | 验签后查会话；区分 401 与 503 |
| `common/GlobalExceptionHandler` | 无需改（AuthFilter 自己写响应） |
| `frontend/src/utils/auth.js` | 503 不清登录态 |
| `frontend/src/api/index.js` | 同上 |

## 八、单测

| 测试类 | 覆盖 |
| --- | --- |
| `SessionStoreTest`（内存实现） | create/find/revoke/revokeAll、索引同步、过期 |
| `TokenServiceSessionTest` | 带 sid 的令牌能验出 sid；无 sid 的历史令牌被识别 |
| `SessionSecretResolverTest` | 三级优先级、密钥文件持久化、读不出时报错而非重置 |
| `AuthFilterSessionTest` | Redis 有会话→放行；无会话→401；Redis 故障→**503**；下载令牌随会话吊销 |
| `RedisSessionStoreIT` | 真实 Redis：TTL、续期、索引一致性、并发登出 |

`AuthFilterSessionTest` 里的 **503 断言**是这次的核心回归点，
与限流分支的 `LoginFailClosedWhenRedisDownTest` 对应。

## 九、升级影响

- **存量令牌一次性失效**：老令牌没有 `sid`，Redis 里也没有会话，因此全部 401。
  上线后所有人需要重新登录一次。这是本分支唯一的一次性代价，必须在发布说明里写明。
- 未配 `HARNESS_TOKEN` 的环境：本次之后重启不再掉登录（密钥落盘），
  但**升级这一次**仍会掉（密钥换了来源）。
- `harness.session-secret` 一旦设置就不要改，改了等于全员下线（与 `HARNESS_SECRET_KEY` 同理）。

## 十、风险与回滚

| 风险 | 缓解 |
| --- | --- |
| Redis 成为强单点（挂了全员登不上） | 这是刻意选择；compose 已配 `restart: unless-stopped` + healthcheck，部署方需知悉 |
| 每个请求多一次 Redis 读 | 验签在查表之前，伪造令牌不消耗 IO；真实会话是单次 `HGETALL`，与既有「每请求回库查用户」相比反而更快 |
| 续期写放大 | 只在剩余 TTL < 1/3 时写，命中的请求占比很低 |
| 密钥文件丢失 | 表现 = 全员掉线（与配错 secret 等价），日志明确提示；不会影响其它数据 |
| 回滚 | 关掉 `harness.session-required=false` 即可退回「纯签名校验」（保留会话能力但不强制），无需回滚代码 |