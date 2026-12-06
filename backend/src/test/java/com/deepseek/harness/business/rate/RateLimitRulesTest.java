package com.deepseek.harness.business.rate;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.HashSet;
import java.util.Set;
import org.junit.jupiter.api.Test;

/**
 * 限流规则表的自检。
 *
 * <p>规则是「什么算滥用」的唯一出处，写错一条的后果是静默的：
 * 容量配成 0 → 任何请求都被拒（全站 429）；id 重复 → 两条规则的桶互相污染；
 * 登录类规则误配 failOpen → Redis 挂掉时撞库防护直接失效。
 * 因此这里把这三类错误钉死。
 */
class RateLimitRulesTest {

    @Test
    void 所有规则的容量与窗口都为正() {
        for (RateLimitRule rule : RateLimitRules.all()) {
            assertTrue(rule.capacity() > 0, rule.id() + " 的容量必须为正");
            assertTrue(rule.windowSeconds() > 0, rule.id() + " 的窗口必须为正");
            assertTrue(rule.refillPerMillis() > 0, rule.id() + " 的补充速率必须为正");
        }
    }

    /** id 是 Redis key 的前缀，重复会让两条规则共用一个桶。 */
    @Test
    void 规则id唯一() {
        Set<String> ids = new HashSet<>();
        for (RateLimitRule rule : RateLimitRules.all()) {
            assertTrue(ids.add(rule.id()), "规则 id 重复: " + rule.id());
        }
    }

    /**
     * 登录 / 改密类规则必须 fail-closed。
     *
     * <p>这几条是「能验证凭证」的入口：Redis 不可用时必须拒绝，
     * 否则 Redis 一挂就等于撞库防护完全失效。
     */
    @Test
    void 凭证类规则必须failClosed() {
        assertTrue(RateLimitRules.LOGIN_IP.failClosed(), "登录 IP 规则必须 fail-closed");
        assertTrue(RateLimitRules.LOGIN_ACCOUNT.failClosed(), "登录账号规则必须 fail-closed");
        assertTrue(RateLimitRules.PASSWORD_ACCOUNT.failClosed(), "改密规则必须 fail-closed");
    }

    /** 业务类规则应 fail-open：限流组件故障不该让用户无法对话。 */
    @Test
    void 业务类规则应failOpen() {
        assertEquals(false, RateLimitRules.CHAT_CONCURRENT.failClosed(), "并发生成规则应 fail-open");
        assertEquals(false, RateLimitRules.SSE_CONNECTIONS.failClosed(), "SSE 连接规则应 fail-open");
    }

    /** 账号维度的限额应比 IP 更严：攻击者可以换 IP，但目标账号只有一个。 */
    @Test
    void 账号限额严于IP限额() {
        assertTrue(RateLimitRules.LOGIN_ACCOUNT.capacity() < RateLimitRules.LOGIN_IP.capacity(), "账号维度应比 IP 维度更严格");
    }

    @Test
    void 容量非正时构造失败() {
        assertThrows(IllegalArgumentException.class, () -> new RateLimitRule("x", 0, 100, false));
        assertThrows(IllegalArgumentException.class, () -> new RateLimitRule("x", 10, 0, false));
        assertThrows(IllegalArgumentException.class, () -> new RateLimitRule("  ", 10, 100, false));
    }

    /** 倍数缩放：容量至少为 1，不能把限额压到「任何请求都被拒」。 */
    @Test
    void 倍数缩小时容量不低于1() {
        RateLimitRule scaled = RateLimitRules.LOGIN_ACCOUNT.scaled(0.01);
        assertTrue(scaled.capacity() >= 1, "缩放后容量不能为 0");
    }

    @Test
    void 倍数放大() {
        RateLimitRule scaled = RateLimitRules.LOGIN_ACCOUNT.scaled(2.0);
        assertEquals(RateLimitRules.LOGIN_ACCOUNT.capacity() * 2, scaled.capacity());
    }

    /** 倍数无效（0/负数）时按 1.0 处理，而不是把容量清零。 */
    @Test
    void 无效倍数按原值处理() {
        assertEquals(
                RateLimitRules.LOGIN_ACCOUNT.capacity(),
                RateLimitRules.LOGIN_ACCOUNT.scaled(0).capacity());
        assertEquals(
                RateLimitRules.LOGIN_ACCOUNT.capacity(),
                RateLimitRules.LOGIN_ACCOUNT.scaled(-5).capacity());
    }

    /** TTL 必须是「回满耗时 × 2」：保证桶回满后 key 还能再活一段，不会刚满就被删。 */
    @Test
    void TTL为回满耗时的两倍() {
        RateLimitRule rule = new RateLimitRule("t", 10, 900, false);
        assertEquals(900L * 1000L * 2L, rule.ttlMillis());
    }

    /**
     * Retry-After 至少 1 秒。
     *
     * <p>返回 0 会让客户端立刻重试，等于没拦。
     */
    @Test
    void 重试秒数至少为1() {
        assertTrue(RateLimitRules.LOGIN_ACCOUNT.retryAfterSeconds(0) >= 1);
        assertTrue(RateLimitRules.LOGIN_ACCOUNT.retryAfterSeconds(999) >= 1);
    }

    /** 剩余越多，等待越短。 */
    @Test
    void 剩余越多等待越短() {
        int waitEmpty = RateLimitRules.LOGIN_ACCOUNT.retryAfterSeconds(0);
        int waitAlmostFull = RateLimitRules.LOGIN_ACCOUNT.retryAfterSeconds(4);
        assertTrue(waitAlmostFull < waitEmpty, "剩余 4 枚时应比剩 0 枚等得短");
        assertNotEquals(waitEmpty, waitAlmostFull);
    }
}
