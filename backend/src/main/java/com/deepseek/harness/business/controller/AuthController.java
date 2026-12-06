package com.deepseek.harness.business.controller;

import com.deepseek.harness.business.pojo.entity.SysUser;
import com.deepseek.harness.business.rate.LoginAttemptGuard;
import com.deepseek.harness.business.rate.RateLimitRules;
import com.deepseek.harness.business.service.TokenService;
import com.deepseek.harness.business.service.UserService;
import com.deepseek.harness.business.session.SessionStore;
import com.deepseek.harness.business.session.SessionStore.SessionStoreUnavailableException;
import com.deepseek.harness.common.ApiResult;
import com.deepseek.harness.common.BizException;
import com.deepseek.harness.config.AuthFilter;
import jakarta.servlet.http.HttpServletRequest;
import java.util.LinkedHashMap;
import java.util.Map;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestAttribute;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * 登录相关接口（用户端与管理端共用）。
 *
 * <p>两端共用同一套登录与令牌：管理端只是<b>多要求一个 admin 角色</b>，
 * 不需要另建一套账号体系——否则同一个人要记两套口令，管理员还得在两处分别维护。
 */
@RestController
@RequestMapping("/api/v1/auth")
@RequiredArgsConstructor
@Slf4j
public class AuthController {

    private final UserService userService;
    private final TokenService tokenService;
    /** 登录失败计数：登录限流按「失败次数」而不是「请求次数」，逻辑见 LoginAttemptGuard。 */
    private final LoginAttemptGuard loginAttemptGuard;
    /** 会话存储：登录时写入、登出时吊销，是「令牌可被撤销」的事实来源。 */
    private final com.deepseek.harness.business.session.SessionStore sessionStore;

    /**
     * 下载用短时效令牌的有效期（秒）。
     *
     * <p>只需覆盖「浏览器把请求发出去」这一段：鉴权在请求开始时做一次，
     * 之后大文件是持续传输，不再重复校验。60 秒足够，也短到没有留存价值。
     */
    private static final long DOWNLOAD_TOKEN_SECONDS = 60;

    /** 会话 id 的随机源（256 位，不可猜测——能猜出 sid 就能删掉别人的会话）。 */
    private static final java.security.SecureRandom SESSION_RANDOM = new java.security.SecureRandom();

    /** 登录请求体。 */
    public record LoginDTO(String username, String password) {}

    /** 改密请求体。 */
    public record ChangePasswordDTO(String oldPassword, String newPassword) {}

    /**
     * 健康检查（**免登录**）。
     *
     * <p>存在的意义：容器 healthcheck / Nginx 探活不能依赖登录态。
     * 这一条只回一个固定串，不查库、不暴露任何业务信息。
     */
    @GetMapping("/health")
    public ApiResult<Map<String, Object>> health() {
        return ApiResult.ok(Map.of("ok", true));
    }

    /**
     * 登录（**免登录**）。
     *
     * <p>返回令牌与用户信息。用户信息里不含任何口令相关字段。
     */
    @PostMapping("/login")
    public ApiResult<Map<String, Object>> login(@RequestBody LoginDTO dto, HttpServletRequest request) {
        String username = dto == null ? null : dto.username();
        String password = dto == null ? null : dto.password();

        // 1) 先查锁定（只读，不扣令牌）。
        //    必须放在 authenticate 之前：BCrypt 校验本身要花 50~100ms CPU，
        //    而这个成本在「判断口令对不对」之前就已经产生。先拦下来才能省掉这笔开销，
        //    否则限流只是「限制尝试次数」，挡不住「用失败请求烧 CPU」。
        LoginAttemptGuard.LockState lock = loginAttemptGuard.checkLocked(request, username);
        if (lock.limiterDown()) {
            // 限流组件不可用：登录必须拒绝，且要给出<b>真实原因</b>。
            // 若放行到 BCrypt，用户会看到「用户名或口令错误」——那是误导，
            // 而且撞库防护恰好在最需要的时候失效。503 也能让部署方立刻发现问题。
            throw new BizException(503, "限流服务暂时不可用，登录已临时关闭，请稍后重试或联系管理员");
        }
        if (lock.locked()) {
            throw new BizException(429, "登录失败次数过多，请在 " + lock.retryAfterSeconds() + " 秒后重试");
        }

        SysUser user;
        try {
            // 2) 到这里才花 BCrypt 的 CPU
            user = userService.authenticate(username, password);
        } catch (BizException e) {
            // 3) 失败才扣令牌（按失败次数限流，不是按请求次数）。
            //    统一话术由 UserService 保证；这里只负责计数，不改变返回内容，
            //    避免「被限流」与「口令错」的差异被用来探测账号是否存在。
            LoginAttemptGuard.LockState now = loginAttemptGuard.recordFailure(request, username);
            if (now.locked()) {
                log.warn("账号 {} 登录失败次数过多，已触发限流（{} 秒）", username, now.retryAfterSeconds());
            }
            throw e;
        }

        // 4) 成功：清掉该账号的失败计数。
        //    否则用户忘口令试了 4 次、第 5 次蒙对后，改好口令仍被旧计数锁 15 分钟。
        loginAttemptGuard.clearFailures(username);

        // 5) 建立会话：先落 Redis，再签发带 sid 的令牌。
        //
        //    顺序不能反：若先签发后落库，中间这一瞬的令牌在 Redis 里查不到会话，
        //    用户拿到手就是个「立即失效」的令牌。先写会话，令牌一定有效。
        //
        //    sid 由这里生成而不是让 TokenService 自己造：签发与存储必须用**同一个值**，
        //    交给两个组件各自生成迟早会不一致。
        String sid = newSessionId();
        try {
            sessionStore.create(
                    sid, user.getId(), user.getUsername(), user.tokenVersionOrZero(), tokenService.ttlMillis());
        } catch (SessionStore.SessionStoreUnavailableException e) {
            // 会话存储不可用：登录失败，且必须说清原因。
            // 此时**不能**退化成「签个不带会话的令牌」——那等于绕过刚建立的撤销能力。
            log.error("登录时会话存储不可用，拒绝本次登录: {}", e.getMessage());
            throw new BizException(503, "会话服务暂时不可用，登录已临时关闭，请稍后重试");
        }

        // 令牌里带上该用户当前的版本号：改密/重置口令后版本 +1，旧令牌会自动失效
        String token = tokenService.issue(user.getId(), user.getUsername(), user.tokenVersionOrZero(), sid);
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("token", token);
        data.put("user", UserService.toVO(user));
        // 前端据此决定「登录后进用户端还是后台」；用户端也可以据此显示「进入后台」入口
        data.put("isAdmin", user.isAdmin());
        log.info("用户 {} 登录成功（角色 {}，会话 {}）", user.getUsername(), user.getRole(), sid);
        return ApiResult.ok(data);
    }

    /**
     * 生成会话 id。
     *
     * <p>用 256 位随机数（Base64URL 无填充）：它会被放进令牌载荷并作为 Redis key 的一部分，
     * 必须不可猜测——可猜测的 sid 等于让别人拿到「删除你的会话」的能力。
     */
    private static String newSessionId() {
        byte[] raw = new byte[32];
        SESSION_RANDOM.nextBytes(raw);
        return java.util.Base64.getUrlEncoder().withoutPadding().encodeToString(raw);
    }

    /**
     * 当前登录用户信息。
     *
     * <p>前端在页面加载时用它确认「令牌还有效、我是谁」，避免拿着过期令牌去调业务接口再逐个报错。
     *
     * <p><b>用户端与管理端的「登录闸门」和「登录态心跳」都依赖本接口</b>：
     * <ul>
     *   <li>闸门（App.vue#ensureLoggedIn）：本地有令牌也要回后端验一次，
     *       不验就会先渲染出完整界面、再被一串 401 顶回来；</li>
     *   <li>心跳（App.vue#checkSession）：定时问一次，管理员改了口令或停用账号时能把人踢回登录页。</li>
     * </ul>
     *
     * <p><b>本接口一旦缺失或改名，表现就是「每次刷新页面都跳登录页」</b>——
     * 闸门拿不到用户信息，只能按「登录态失效」处理。回归用例见 AuthMeEndpointTest。
     */
    @GetMapping("/me")
    public ApiResult<Map<String, Object>> me(@RequestAttribute(name = AuthFilter.ATTR_USER_ID) Long userId) {
        SysUser user = userService.require(userId);
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("user", UserService.toVO(user));
        data.put("isAdmin", user.isAdmin());
        return ApiResult.ok(data);
    }
    /**
     * 为「浏览器直发请求」签发一个短时效令牌（需登录）。
     *
     * <p>使用场景：导出 ZIP、下载产物、图片预览这类请求由浏览器直接发起
     * （顶层导航或 {@code <img src>}），<b>无法附加 X-Auth-Token 请求头</b>，
     * 只认请求头就会一律 401。前端先调本接口拿一个几十秒有效的令牌，
     * 再拼进下载 URL 的查询参数。
     *
     * <p>为什么不直接把长效令牌放进 URL：
     * URL 会进访问日志、浏览器历史、Referer 头，长效令牌出现在那里等于长期凭证泄露。
     * 短时效令牌即使被记录，几十秒后自动失效；它仍绑定令牌版本校验，
     * 用户改密后立刻不可用。
     *
     * <p>有效期 60 秒：足够浏览器把下载请求发出去（大文件是发出后持续传输，
     * 校验只在请求开始时做一次），又短到没有留存价值。
     *
     * <p><b>必须沿用发起人的 sid</b>：否则「登出后 60 秒内的下载链接仍然可用」——
     * 那正是会话撤销要解决的问题，留这个后门等于白做。
     */
    @PostMapping("/download-token")
    public ApiResult<Map<String, Object>> downloadToken(
            @RequestAttribute(name = AuthFilter.ATTR_USER_ID) Long userId,
            @RequestAttribute(name = AuthFilter.ATTR_SESSION_ID) String sid) {
        SysUser user = userService.require(userId);
        String token = tokenService.issueShortLived(
                user.getId(), user.getUsername(), user.tokenVersionOrZero(), sid, DOWNLOAD_TOKEN_SECONDS);
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("token", token);
        data.put("expiresIn", DOWNLOAD_TOKEN_SECONDS);
        return ApiResult.ok(data);
    }

    /**
     * 修改自己的口令（需登录）。
     *
     * <p><b>这里也要记限流</b>：该接口接受旧口令，等于给了「拿着别人令牌试口令」的通道。
     * 按用户 id 计数（不按 IP：这一步已经知道是谁了，按用户更准，
     * 也避免同一 NAT 下一个人试错锁住全公司）。
     *
     * <p>只记<b>失败</b>，成功时清掉——与登录同理：改成功后不该还留着旧计数。
     */
    @PostMapping("/change-password")
    public ApiResult<Void> changePassword(
            @RequestAttribute(name = AuthFilter.ATTR_USER_ID) Long userId, @RequestBody ChangePasswordDTO dto) {
        // 先查是否已被锁：旧口令校验同样要跑 BCrypt，先拦下来才能省掉这笔 CPU
        int remaining = loginAttemptGuard.peekPasswordAttempts(userId);
        if (remaining < 0) {
            // 与登录一致：限流组件不可用时拒绝，并说明真实原因（不改密 = 不能验证旧口令）
            throw new BizException(503, "限流服务暂时不可用，修改口令已临时关闭，请稍后重试");
        }
        if (remaining == 0) {
            throw new BizException(
                    429, "旧口令尝试次数过多，请在 " + RateLimitRules.PASSWORD_ACCOUNT.retryAfterSeconds(0) + " 秒后重试");
        }
        try {
            userService.changeOwnPassword(
                    userId, dto == null ? null : dto.oldPassword(), dto == null ? null : dto.newPassword());
        } catch (BizException e) {
            // 只有「原口令不正确」算凭证失败；「新口令太短」这类校验错误不该计入，
            // 否则用户被自己的弱口令校验错误锁住，无法改密。
            if (e.getMessage() != null && e.getMessage().contains("原口令")) {
                loginAttemptGuard.recordPasswordFailure(userId);
            }
            throw e;
        }
        loginAttemptGuard.clearPasswordFailures(userId);
        return ApiResult.ok();
    }

    /**
     * 登出。
     *
     * <p><b>现在是真的登出</b>：从 Redis 删除该会话，令牌立即失效。
     * 此前是无状态令牌，这里只返回 ok、前端删掉本地令牌而已——
     * 令牌若已泄露（截图、日志、共享机器），登出<b>不会</b>让它失效。
     *
     * <p>删除失败不影响本次返回：前端无论如何都要清本地登录态，
     * 而残留的会话会在 TTL 到期后自然消失。但会记 ERROR——
     * 这说明「用户以为登出了，其实服务端还认这枚令牌」。
     */
    @PostMapping("/logout")
    public ApiResult<Void> logout(@RequestAttribute(name = AuthFilter.ATTR_SESSION_ID) String sid) {
        try {
            sessionStore.revoke(sid);
        } catch (SessionStoreUnavailableException e) {
            log.error("[会话] 登出时删除会话 {} 失败，该令牌在 TTL 到期前仍然有效: {}", sid, e.getMessage());
        }
        return ApiResult.ok();
    }
}
