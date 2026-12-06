# 登录鉴权绕过修复 —— 设计

> 分支：`fix/auth-bypass`

## 一、总体思路

三层，各管一件事，任一层单独失效都不会导致越权：

| 层 | 组件 | 职责 | 失效后果 |
| --- | --- | --- | --- |
| 部署层 | `LocalAccessFilter`（既有） | 请求是否来自可信入口（令牌 / Host / Origin） | 已 fail-closed，本次只统一路径归一化 |
| 业务层 | `AuthFilter`（本次重写） | 这个请求代表谁、能不能用这个功能 | 本次修复的主体 |
| 兜底层 | `AuthGuardInterceptor`（本次新增） | 「进了 Controller 却没有人」一律拒绝 | 把 fail-open 的注解兜住 |

## 二、`RequestPaths`：唯一可信的路径归一化

新增 `common/RequestPaths.java`，把「Tomcat 实际路由用的路径」这件事收敛成一处实现：

```java
public static String normalize(String rawUri)
```

处理顺序（顺序不可换）：

1. `UriUtils.decode` 解码百分号转义；失败则**原样返回**（不匹配任何白名单）。
2. `\` 统一成 `/`。
3. 逐段处理：先切掉 `;` 之后的 matrix 参数，再丢弃空段与 `.`，
   `..` 则弹出上一段；**若 `..` 溢出到根之上，原样返回**（宁可多校验）。

返回值为「以 `/` 开头、段已归一化」的路径。

**为什么把 `..` 溢出与解码失败都设为「原样返回」而不是抛异常**：
调用方（两个 Filter + 拦截器）的判定逻辑是「命中白名单才放行」，
原样返回的路径必然不命中白名单，于是自动落到完整校验分支。
这是 fail-closed 的实现方式：**异常路径往「更严格」一侧走**，而不是往「放行」一侧走。

`LocalAccessFilter` 里原有的 `normalizedPath()` / `normalizeSegments()` 删除，
改为调用 `RequestPaths.normalize`。两份实现迟早会漂移——这次 `AuthFilter` 出事，
就是因为当初没把 `LocalAccessFilter` 的经验抄过去。**同一条规则只留一份实现。**

> 注意：`LocalAccessFilter` 原实现没剥 `;matrix` 参数。它当时是 fail-closed 所以没被绕过，
> 但统一之后行为更严格了，属于顺带修好的隐患。

## 三、`AuthFilter` 重写要点

### 3.1 判定改为 fail-closed

改造前（黑名单式，出事的根源）：

```java
String path = req.getRequestURI();
if (!path.startsWith("/api/")) { chain.doFilter(...); return; }   // 不像 API 就直接放行
```

改造后：

```java
String path = RequestPaths.normalize(req.getRequestURI());   // 归一化，与路由一致
if (isPublicPath(path)) { chain.doFilter(...); return; }      // 只认显式白名单
// 其余一律走登录校验
```

`isPublicPath` 由「精确匹配清单 + 前缀清单」构成，清单之外默认要登录。
这样「新增接口忘了登记」的后果是**多要一次登录**，而不是裸奔。

### 3.2 非 `/api/` 路径的处理

归一化后仍不是 `/api/` 开头的请求（静态资源、`/error` 转发等）照旧放行——
它们不会被路由到任何业务 Controller。因为路径已经归一化，
`/%61pi/...`、`/api;x/...` 在这一步之前就已经被识别成 `/api/...`，不会漏到这条分支。

### 3.3 后台角色校验留在过滤器里

`path.startsWith("/api/v1/admin/")` 的判断改用**归一化后的 path**。
保持「在过滤器里统一要求 admin」而不是每个 Controller 加注解：
新增后台接口不会因为忘了加注解而变成越权入口。

### 3.4 `loginRequired=false` 的行为收敛

原来这个开关直接 `return` 放行**包括 `/api/v1/admin/**`**，与文档「不等于后台免登录」不符。
改为：开关只影响「登录态校验」，**admin 路径的前缀判断提到开关之前**，
即后台接口在任何情况下都需要 admin 身份。老部署过渡时仍然能用，
但不会顺带把后台开出去。

### 3.5 下载令牌加作用域（scope）

`TokenService` 增加 `scope` 载荷字段：

| scope | 签发入口 | 允许的路径 |
| --- | --- | --- |
| `session`（默认） | `/auth/login` | 全部（但仍要过 admin 前缀校验） |
| `download` | `/auth/download-token` | 仅 `allowsTokenInQuery(path)` 为真的下载类路径 |

校验时：`scope=download` 的令牌出现在非下载路径上 → 按未登录处理（401）。
这样即使 60 秒令牌被记录在日志里，也无法用来调业务接口。

### 3.6 `allowsTokenInQuery` 收紧

原来是「精确清单 + 后缀 `/export`、`/download`」。后缀匹配是必要之恶（路径带 id），
但要显式列出全部允许的**方法**：只有 `GET` 才接受查询参数令牌。
写操作（PUT/POST/DELETE）永远不接受 URL 里的令牌——否则一个 `<img src>` 就能触发写。

## 四、`AuthGuardInterceptor`：兜住 fail-open 的注解

现状：19 处 Controller 用 `@RequestAttribute(required = false) Long userId`，
拿到 `null` 之后 `SessionService#require(null, id)` 会**跳过归属校验**。
这是「靠每个 Controller 记得」的设计，漏一个就是越权。

新增 `config/AuthGuardInterceptor`，注册到 `/api/**`，在 `preHandle` 里：

```
路径命中公开白名单        → 放行
loginRequired=false       → 放行
ATTR_USER_ID 已存在       → 放行
否则                      → 401（"未登录"）
```

意义：把「上游过滤器漏设属性」这件事从**静默越权**变成**明确 401**。
它不替代 `AuthFilter`，而是它的最后一道保险。

**为什么不直接改那 19 处注解为 `required = true`**：
那样「登录校验关闭（过渡模式）」时会全部 500/400，破坏过渡能力；
而且注解报错是 Spring 的参数解析异常，文案对用户不友好。拦截器能给出与登录一致的 401 JSON。

## 五、`auth-exempt-paths` 自保

`harness.auth-exempt-paths` 允许配任意前缀，配成 `/api` 就等于关掉部署层三道防线。
新增启动校验（`SecurityStartupWarnings` 内）：

- 某项归一化后等于 `/api` 或以 `/api/` 开头 → **ERROR 日志 + 忽略该项**；
- 其余项照常生效，但启动时逐条打印生效清单，让部署方能一眼核对。

「告警并忽略」而不是「启动失败」：这是安全兜底，不该让服务起不来；
但也不能默默生效——否则日志里看不出防线被关掉了。

## 六、`restore` 改 POST

`GET /api/v1/admin/sessions/{id}/restore` → `POST`。同步改：

| 位置 | 改动 |
| --- | --- |
| `AdminSessionController#restore` | `@GetMapping` → `@PostMapping` |
| `admin/src/api/index.js` | `restoreSession` 增加 `method: 'POST'` |

## 七、前端文案

`frontend/src/api/index.js#friendlyMessage` 里 401/403 的兜底文案还是部署令牌时代的
「请检查访问令牌是否已配置且正确」。改为登录语义：401 提示重新登录，403 提示权限不足。
（后端返回中文业务消息时本来就直接用，这里只影响兜底文案。）

## 八、回归测试

新增 `AuthFilterPathBypassTest`，对每条绕过向量断言 401 + 未放行到下游：

| 向量 | 说明 |
| --- | --- |
| `/%61pi/v1/sessions` | 首段 a 编码 |
| `/a%70i/v1/sessions` | 首段 p 编码 |
| `/api;x/v1/sessions` | matrix 参数 |
| `/api;/v1/sessions` | 空 matrix 参数 |
| `/api/v1/sessions%2f..%2fadmin/users` | 段内编码 + 上跳 |
| `/foo/../api/v1/sessions` | `.` / `..` 归一化 |
| `/api\v1\sessions` | 反斜杠 |
| `//api/v1/sessions` | 多重斜杠 |

并补正向用例：明文路径 + 无令牌 = 401；`/auth/health` 放行；带合法令牌放行。

`RequestPathsTest` 单独覆盖归一化器本身（含 `..` 溢出、非法转义、matrix 参数）。

## 九、实机验收

```bash
for p in "/%61pi/v1/sessions" "/api;x/v1/sessions" "/%61pi/v1/admin/users" \
         "/api;x/v1/admin/users" "/%61pi/v1/files/list?root=/"; do
  printf "%-40s -> " "$p"; curl -s -o /dev/null -w "%{http_code}\n" "http://127.0.0.1:8080$p"
done
# 期望：全部 401
curl -s -o /dev/null -w "health=%{http_code}\n" http://127.0.0.1:8080/api/v1/auth/health   # 200
```

## 十、风险与回滚

- 风险：归一化实现若与 Tomcat 行为不一致，可能出现「本该放行的被拦」。
  缓解：白名单只有 3 条（health / login / auth/public 前缀），影响面极小；
  且 `RequestPathsTest` 覆盖了各变形。
- 风险：`AuthGuardInterceptor` 误拦。缓解：它只拦「路径不在白名单且没有 `ATTR_USER_ID`」，
  正常链路一定设置了该属性。
- 回滚：本分支改动集中在 4 个文件 + 3 个新增文件，`git revert` 单个提交即可。