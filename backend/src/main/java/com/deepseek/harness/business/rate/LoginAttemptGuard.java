package com.deepseek.harness.business.rate;

import com.deepseek.harness.business.config.HarnessProperties;
import jakarta.servlet.http.HttpServletRequest;
import java.util.Locale;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

/**
 * 登录失败守卫：把「按失败次数限流」这件事从 Controller 里抽出来。
 *
 * <p><b>为什么不能简单用一个拦截器搞定</b>：登录接口的限流语义与其它接口不同。
 *
 * <ul>
 *   <li>其它接口：按<b>请求</b>扣令牌——请求进来就算一次消耗。</li>
 *   <li>登录接口：按<b>失败</b>扣令牌——只有口令错误才扣。
 *       若按请求扣，正常用户一天登录三五次也会被误伤；而攻击者一旦成功就不再需要登录，
 *       按请求扣等于惩罚正常用户、放过成功的攻击者。</li>
 * </ul>
 *
 * <p><b>更重要的是执行顺序</b>：BCrypt 校验本身就要消耗 50~100ms CPU，
 * 且这个成本在「判断口令对不对」<b>之前</b>就已经产生。
 * 所以「是否已锁定」的检查必须在进入 BCrypt 之前完成：
 *
 * <pre>
 * 1. checkLocked(...)      ← 只读探测，不扣令牌，锁定则直接拒绝（省下 BCrypt）
 * 2. userService.authenticate(...)  ← 到这里才花 CPU
 * 3. 失败 → recordFailure(...)      ← 扣令牌
 *    成功 → clearFailures(...)      ← 清零
 * </pre>
 *
 * <h2>Redis 不可用时必须「明确拒绝」</h2>
 *
 * <p>这里有一条来自真实缺陷的约束：{@code peek()} 最初在 Redis 故障时兜底返回「满桶」，
 * 于是守卫认为「没被限流」而放行到 BCrypt，最终返回<b>「用户名或口令错误」</b>。
 * 后果有两层：
 *
 * <ul>
 *   <li>用户看到的是「你口令输错了」——完全误导，他其实是 Redis 挂了；</li>
 *   <li>撞库防护在最需要生效的时刻<b>静默失效</b>。</li>
 * </ul>
 *
 * <p>现在约定 {@code peek()} 用<b>负数</b>表示「取不到数据」，
 * 守卫据此返回 {@link LockState#rateLimiterDown()}，由 Controller 转成 503。
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class LoginAttemptGuard {

    private final RateLimiter limiter;

    private final ClientIpResolver ipResolver;

    private final HarnessProperties props;

    /**
     * 判定结果：是否被锁、该等多久、限流组件是否不可用。
     *
     * @param locked 是否已锁定
     * @param retryAfterSeconds 建议客户端等待的秒数（未锁定时为 0）
     * @param limiterDown 限流组件（Redis）不可用——登录必须拒绝且给出「服务暂时不可用」，
     *     不能伪装成「口令错误」
     */
    public record LockState(boolean locked, int retryAfterSeconds, boolean limiterDown) {

        public static LockState unlocked() {
            return new LockState(false, 0, false);
        }

        /** 因失败次数过多而锁定。 */
        public static LockState lockedUntil(int retryAfterSeconds) {
            return new LockState(true, retryAfterSeconds, false);
        }

        /** 限流组件不可用：必须拒绝登录并说明原因，不能伪装成「口令错误」。 */
        public static LockState rateLimiterDown() {
            return new LockState(true, 0, true);
        }
    }

    /**
     * 登录前检查：该 IP 或该账号是否已被锁定。
     *
     * <p><b>只读</b>，不消耗令牌。若这一步也扣令牌，被锁的人每次重试都在刷新补充时间戳，
     * 桶永远补不满，锁定就变成无限期。
     */
    public LockState checkLocked(HttpServletRequest request, String username) {
        if (!props.getRateLimit().isEnabled()) {
            return LockState.unlocked();
        }
        String ip = ipResolver.resolve(request);

        // 先看 IP：这是攻击者最难绕的一维
        int ipRemaining = limiter.peek(RateLimitRules.LOGIN_IP, ip);
        if (ipRemaining < 0) {
            // 约定：peek 返回负数表示「取不到数据」（Redis 不可用）
            return LockState.rateLimiterDown();
        }
        if (ipRemaining <= 0) {
            return LockState.lockedUntil(RateLimitRules.LOGIN_IP.retryAfterSeconds(ipRemaining));
        }

        // 再看账号：防止「换 IP 打同一个账号」
        String account = normalizeAccount(username);
        if (account != null) {
            int accountRemaining = limiter.peek(RateLimitRules.LOGIN_ACCOUNT, account);
            if (accountRemaining < 0) {
                return LockState.rateLimiterDown();
            }
            if (accountRemaining <= 0) {
                return LockState.lockedUntil(RateLimitRules.LOGIN_ACCOUNT.retryAfterSeconds(accountRemaining));
            }
        }
        return LockState.unlocked();
    }

    /**
     * 记录一次失败：IP 与账号各扣 1 枚。
     *
     * <p>两个维度都要扣：只扣 IP 挡不住「换 IP 打同一账号」；
     * 只扣账号挡不住「同一 IP 打一堆账号」（撞库字典）。
     *
     * @return 若本次失败后已触发锁定，返回锁定状态（便于给用户明确提示），否则 unlocked
     */
    public LockState recordFailure(HttpServletRequest request, String username) {
        if (!props.getRateLimit().isEnabled()) {
            return LockState.unlocked();
        }
        String ip = ipResolver.resolve(request);
        RateLimiter.Decision ipDecision = limiter.tryAcquire(RateLimitRules.LOGIN_IP, ip, 1);

        RateLimiter.Decision accountDecision = RateLimiter.Decision.allow(0);
        String account = normalizeAccount(username);
        if (account != null) {
            accountDecision = limiter.tryAcquire(RateLimitRules.LOGIN_ACCOUNT, account, 1);
        }

        if (ipDecision.remaining() <= 0) {
            return LockState.lockedUntil(RateLimitRules.LOGIN_IP.retryAfterSeconds(ipDecision.remaining()));
        }
        if (account != null && accountDecision.remaining() <= 0) {
            return LockState.lockedUntil(RateLimitRules.LOGIN_ACCOUNT.retryAfterSeconds(accountDecision.remaining()));
        }
        return LockState.unlocked();
    }

    /** 登录成功：清掉该账号的失败计数（IP 的不清——同一 IP 上的其它账号仍可能在被攻击）。 */
    public void clearFailures(String username) {
        if (!props.getRateLimit().isEnabled()) {
            return;
        }
        String account = normalizeAccount(username);
        if (account != null) {
            limiter.reset(RateLimitRules.LOGIN_ACCOUNT, account);
        }
    }

    /**
     * 改密接口：查询该用户还剩几次旧口令尝试机会（只读，不扣）。
     *
     * @return 剩余次数；<b>负数</b>表示限流组件不可用（调用方应返回 503）
     */
    public int peekPasswordAttempts(Long userId) {
        if (!props.getRateLimit().isEnabled() || userId == null) {
            return RateLimitRules.PASSWORD_ACCOUNT.capacity();
        }
        return limiter.peek(RateLimitRules.PASSWORD_ACCOUNT, String.valueOf(userId));
    }

    /** 改密接口：记录一次旧口令错误。 */
    public void recordPasswordFailure(Long userId) {
        if (!props.getRateLimit().isEnabled() || userId == null) {
            return;
        }
        limiter.tryAcquire(RateLimitRules.PASSWORD_ACCOUNT, String.valueOf(userId), 1);
    }

    /** 改密成功：清掉旧口令错误计数。 */
    public void clearPasswordFailures(Long userId) {
        if (!props.getRateLimit().isEnabled() || userId == null) {
            return;
        }
        limiter.reset(RateLimitRules.PASSWORD_ACCOUNT, String.valueOf(userId));
    }

    /**
     * 账号归一化（小写 + trim）。
     *
     * <p><b>必须做</b>：库的排序规则大小写不敏感，{@code Admin} 与 {@code admin} 是同一个账号。
     * 若按原样做 key，攻击者每次改变大小写就能拿到新的桶，把 5 次限额变成 2^5 次。
     */
    static String normalizeAccount(String username) {
        if (username == null) {
            return null;
        }
        String name = username.trim();
        return name.isEmpty() ? null : name.toLowerCase(Locale.ROOT);
    }
}
