package com.deepseek.harness.business.rate;

import com.deepseek.harness.business.config.HarnessProperties;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.stereotype.Component;

/**
 * 基于 Redis 的令牌桶限流实现。
 *
 * <p><b>为什么必须是 Redis 而不是进程内 Map</b>：
 * <ol>
 *   <li>进程内计数<b>重启即清零</b>——攻击者只要等一次重启（或主动触发）就能把限额刷回来；</li>
 *   <li>多实例不共享——本项目的 Docker 部署已包含 nginx + backend，
 *       将来扩到两副本时进程内计数等于把限额翻倍。</li>
 * </ol>
 *
 * <h2>三个实现要点</h2>
 *
 * <p><b>1. 用 Lua 保证原子。</b>「读桶 → 补令牌 → 扣减 → 写回」必须是原子的，
 * 否则两个并发请求会各自读到满桶、各自放行一次，限额直接失效
 * （这正是「并发下压测发现限流不生效」的典型成因）。
 *
 * <p><b>2. 时间取 Redis 的 TIME，不取应用时钟。</b>多实例部署时各机器时钟可能有偏差，
 * 用应用时钟会让「谁的时钟快」影响限流判定。Redis 是单一时钟源。
 *
 * <p><b>3. 用 ts 自己算补充，不靠 key 过期做窗口。</b>
 * 若靠 {@code EXPIRE} 表示「窗口重置」，会出现「桶刚被消耗空、key 一过期
 * 下次直接拿到满桶」的突变，攻击者可以卡着过期点做双倍突发。
 * 这里 {@code PEXPIRE} 只用于<b>回收长期不用的 key</b>，给的值是「回满耗时 × 2」。
 *
 * <h2>故障降级</h2>
 *
 * <p>Redis 不可用时不抛异常给调用方，而是按 {@link RateLimitRule#failClosed()} 决定：
 * 登录类拒绝（503），业务类放行（WARN 日志限频）。理由见
 * {@code docs/design/rate-limit/01-requirements.md} 3.4 节：
 * 登录是唯一能拿凭证的入口，宁可登不上也不能让对方无限撞库；
 * 而业务接口因为限流组件故障整体 503，影响面远大于「被多刷几次」。
 */
@Slf4j
@Component
public class RedisRateLimiter implements RateLimiter {

    /** key 前缀：所有限流 key 都以此开头，便于监控与清理。 */
    static final String KEY_PREFIX = "rl:";

    /**
     * 令牌桶脚本。
     *
     * <p>与 {@link TokenBucketState#tryAcquire} 的数学逻辑必须逐行对应——
     * 任何一侧改动都要同步另一侧，{@code TokenBucketStateTest} 覆盖纯函数、
     * 集成测试覆盖脚本。
     */
    private static final String TOKEN_BUCKET_LUA =
            """
            local key         = KEYS[1]
            local capacity    = tonumber(ARGV[1])
            local refillPerMs = tonumber(ARGV[2])
            local cost        = tonumber(ARGV[3])
            local ttlMs       = tonumber(ARGV[4])

            -- 时间源统一取 Redis，避免多实例时钟偏差影响限流判定
            local t   = redis.call('TIME')
            local now = tonumber(t[1]) * 1000 + math.floor(tonumber(t[2]) / 1000)

            local bucket = redis.call('HMGET', key, 'tokens', 'ts')
            local tokens = tonumber(bucket[1])
            local ts     = tonumber(bucket[2])

            -- 首次访问：给一个满桶（新客户端不该一上来就被拦）
            if tokens == nil or ts == nil then
              tokens = capacity
              ts = now
            end

            -- 先补充再扣减（顺序不可换：先扣的话空桶永远扣不动）
            local elapsed = now - ts
            if elapsed > 0 then
              tokens = math.min(capacity, tokens + elapsed * refillPerMs)
              ts = now
            end

            local allowed = 0
            if tokens + 1e-9 >= cost then
              tokens = tokens - cost
              allowed = 1
            end

            redis.call('HMSET', key, 'tokens', tostring(tokens), 'ts', tostring(ts))
            -- 兜底回收：桶自然回满后 key 再活一段时间就消失，不会永久堆积
            redis.call('PEXPIRE', key, ttlMs)

            -- 第二个返回值：剩余整数枚（供 X-RateLimit-Remaining / Retry-After）
            return { allowed, math.floor(tokens + 1e-9) }
            """;

    /**
     * 只读查询脚本（不扣令牌）。
     *
     * <p>用于登录前判断「是否已被锁定」：这一步不能消耗令牌，
     * 否则被锁的人每次重试都在刷新 ts，桶永远补不满、锁定变成无限期。
     * 但仍会写回补充后的状态（补充是单调的，重复执行结果一致）。
     */
    private static final String PEEK_LUA =
            """
            local key         = KEYS[1]
            local capacity    = tonumber(ARGV[1])
            local refillPerMs = tonumber(ARGV[2])
            local ttlMs       = tonumber(ARGV[3])

            local t   = redis.call('TIME')
            local now = tonumber(t[1]) * 1000 + math.floor(tonumber(t[2]) / 1000)

            local bucket = redis.call('HMGET', key, 'tokens', 'ts')
            local tokens = tonumber(bucket[1])
            local ts     = tonumber(bucket[2])

            if tokens == nil or ts == nil then
              -- 没有桶 = 从未失败过 = 满桶
              return capacity
            end

            local elapsed = now - ts
            if elapsed > 0 then
              tokens = math.min(capacity, tokens + elapsed * refillPerMs)
              redis.call('HMSET', key, 'tokens', tostring(tokens), 'ts', tostring(now))
              redis.call('PEXPIRE', key, ttlMs)
            end

            return math.floor(tokens + 1e-9)
            """;

    /**
     * 占名额脚本（并发计数）。
     *
     * <p>「先 INCR 再看是否超限，超了就回滚」——必须是原子的，
     * 否则两个请求同时读到 n=2（上限 3）都会通过，实际变成 4 个。
     */
    private static final String ACQUIRE_SLOT_LUA =
            """
            local key      = KEYS[1]
            local capacity = tonumber(ARGV[1])
            local ttlMs    = tonumber(ARGV[2])

            local n = redis.call('INCR', key)
            if n > capacity then
              redis.call('DECR', key)
              return { 0, n - 1 }
            end
            -- 每次占位都续期：TTL 是「漏了释放」的兜底，不是正常回收手段
            redis.call('PEXPIRE', key, ttlMs)
            return { 1, capacity - n }
            """;

    /** 释放名额：减到 0 或以下就直接删 key（避免残留 -1 之类的脏值）。 */
    private static final String RELEASE_SLOT_LUA =
            """
            local key = KEYS[1]
            local n = redis.call('DECR', key)
            if n <= 0 then
              redis.call('DEL', key)
              return 0
            end
            return n
            """;

    private static final DefaultRedisScript<List> TOKEN_BUCKET_SCRIPT =
            new DefaultRedisScript<>(TOKEN_BUCKET_LUA, List.class);

    private static final DefaultRedisScript<Long> PEEK_SCRIPT = new DefaultRedisScript<>(PEEK_LUA, Long.class);

    private static final DefaultRedisScript<List> ACQUIRE_SLOT_SCRIPT =
            new DefaultRedisScript<>(ACQUIRE_SLOT_LUA, List.class);

    private static final DefaultRedisScript<Long> RELEASE_SLOT_SCRIPT =
            new DefaultRedisScript<>(RELEASE_SLOT_LUA, Long.class);

    private final StringRedisTemplate redis;

    private final HarnessProperties props;

    /** Redis 故障日志限频：同一原因 60 秒内只打一条，否则 Redis 挂掉时日志会被打爆。 */
    private final AtomicLong lastFailureLogAt = new AtomicLong(0);

    private static final long FAILURE_LOG_INTERVAL_MS = 60_000L;

    public RedisRateLimiter(StringRedisTemplate redis, HarnessProperties props) {
        this.redis = redis;
        this.props = props;
    }

    @Override
    public Decision tryAcquire(RateLimitRule rule, String keySuffix, int cost) {
        if (!props.getRateLimit().isEnabled()) {
            // 总开关关闭：直接放行。启动时已打过 WARN，这里不再重复。
            return Decision.allow(rule.capacity());
        }
        RateLimitRule effective = rule.scaled(props.getRateLimit().getMultiplier());
        String key = key(rule, keySuffix);
        try {
            List<?> result = redis.execute(
                    TOKEN_BUCKET_SCRIPT,
                    List.of(key),
                    String.valueOf(effective.capacity()),
                    String.valueOf(effective.refillPerMillis()),
                    String.valueOf(cost),
                    String.valueOf(effective.ttlMillis()));
            if (result == null || result.size() < 2) {
                // 脚本返回值异常：按放行处理（业务类）或拒绝（登录类），与故障策略一致
                return onFailure(rule, "脚本返回异常");
            }
            boolean allowed = toLong(result.get(0)) == 1L;
            int remaining = (int) toLong(result.get(1));
            if (allowed) {
                return Decision.allow(remaining);
            }
            return Decision.deny(remaining, effective.retryAfterSeconds(remaining));
        } catch (RuntimeException e) {
            return onFailure(rule, e.getMessage());
        }
    }

    @Override
    public int peek(RateLimitRule rule, String keySuffix) {
        RateLimitRule effective = rule.scaled(props.getRateLimit().getMultiplier());
        String key = key(rule, keySuffix);
        try {
            Long remaining = redis.execute(
                    PEEK_SCRIPT,
                    List.of(key),
                    String.valueOf(effective.capacity()),
                    String.valueOf(effective.refillPerMillis()),
                    String.valueOf(effective.ttlMillis()));
            return remaining == null ? effective.capacity() : remaining.intValue();
        } catch (RuntimeException e) {
            // 返回 <b>负数</b>表示「取不到数据」（Redis 不可用），而不是返回满桶。
            //
            // 早先这里返回满桶（capacity），本意是「查询失败就当没被限流」，
            // 但登录侧据此会把请求放行到 BCrypt，最后返回「口令错误」——
            // 等于把「Redis 挂了」伪装成「你口令输错了」，撞库防护在最该生效时静默失效。
            // 现在由调用方按负数识别故障，登录返回明确的 503。
            logFailure("peek " + rule.id(), e.getMessage());
            return -1;
        }
    }

    @Override
    public void reset(RateLimitRule rule, String keySuffix) {
        try {
            redis.delete(key(rule, keySuffix));
        } catch (RuntimeException e) {
            // 清零失败不影响本次登录成功：最坏结果是失败计数没被清掉，
            // 用户下次被多挡几次。不该因此让登录失败。
            logFailure("reset " + rule.id(), e.getMessage());
        }
    }

    @Override
    public boolean acquireSlot(RateLimitRule rule, String keySuffix) {
        RateLimitRule effective = rule.scaled(props.getRateLimit().getMultiplier());
        if (!props.getRateLimit().isEnabled()) {
            return true;
        }
        try {
            List<?> result = redis.execute(
                    ACQUIRE_SLOT_SCRIPT,
                    List.of(key(rule, keySuffix)),
                    String.valueOf(effective.capacity()),
                    String.valueOf(effective.ttlMillis()));
            return result != null && !result.isEmpty() && toLong(result.get(0)) == 1L;
        } catch (RuntimeException e) {
            // 并发计数属于业务类：组件故障时不拦用户
            logFailure("acquireSlot " + rule.id(), e.getMessage());
            return true;
        }
    }

    @Override
    public void releaseSlot(RateLimitRule rule, String keySuffix) {
        try {
            redis.execute(RELEASE_SLOT_SCRIPT, List.of(key(rule, keySuffix)));
        } catch (RuntimeException e) {
            // 漏释放的后果是「用户计数偏高」，靠 TTL 兜底恢复，不应影响业务
            logFailure("releaseSlot " + rule.id(), e.getMessage());
        }
    }

    /** 完整 key：{@code rl:<规则 id>:<后缀>}。规则 id 前缀保证不同规则的桶互不干扰。 */
    static String key(RateLimitRule rule, String keySuffix) {
        return KEY_PREFIX + rule.id() + ":" + (keySuffix == null ? "-" : keySuffix);
    }

    /**
     * 故障处理：按规则决定放行还是拒绝。
     *
     * <p>登录类（failClosed）返回「拒绝」，业务类按 {@code fail-open-when-redis-down} 配置决定。
     * 无论哪种都要留日志——否则 Redis 挂了半年没人发现，限流等于不存在。
     */
    private Decision onFailure(RateLimitRule rule, String reason) {
        logFailure(rule.id(), reason);
        if (rule.failClosed()) {
            // 登录 / 改密：恒定拒绝，不受 fail-open 配置影响。
            // 理由：登录是唯一能拿到凭证的入口，宁可暂时登不上，也不能让对方无限撞库；
            // 而 503 会立刻把「Redis 挂了」这件事暴露给部署方。
            return Decision.deny(0, 30);
        }
        if (props.getRateLimit().isFailOpenWhenRedisDown()) {
            // 业务接口：放行。因为限流组件故障导致业务整体 503，影响面远大于「被多刷几次」。
            return Decision.allow(rule.capacity());
        }
        // 部署方选择严格模式：连业务接口也拒绝
        return Decision.deny(0, 30);
    }

    private void logFailure(String scope, String reason) {
        long now = System.currentTimeMillis();
        long last = lastFailureLogAt.get();
        if (now - last < FAILURE_LOG_INTERVAL_MS || !lastFailureLogAt.compareAndSet(last, now)) {
            return;
        }
        log.warn("[限流] Redis 访问失败（{}），已按规则降级；60 秒内不再重复告警: {}", scope, reason);
    }

    private static long toLong(Object value) {
        if (value instanceof Number n) {
            return n.longValue();
        }
        if (value instanceof String s) {
            try {
                return Long.parseLong(s.trim());
            } catch (NumberFormatException e) {
                return 0L;
            }
        }
        return 0L;
    }
}
