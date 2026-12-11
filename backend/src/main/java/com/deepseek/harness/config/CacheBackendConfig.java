package com.deepseek.harness.config;

import com.deepseek.harness.business.config.HarnessProperties;
import com.deepseek.harness.business.rate.MemoryRateLimiter;
import com.deepseek.harness.business.rate.RateLimiter;
import com.deepseek.harness.business.rate.RedisRateLimiter;
import com.deepseek.harness.business.session.MemorySessionStore;
import com.deepseek.harness.business.session.RedisSessionStore;
import com.deepseek.harness.business.session.SessionStore;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.data.redis.core.StringRedisTemplate;

/**
 * 缓存与共享状态的装配：按 {@code harness.cache.type} 在 Redis 与进程内实现之间二选一。
 *
 * <h2>为什么单独一个配置类</h2>
 *
 * <p>两个实现类上原本各有 {@code @Component}，那样会<b>同时</b>存在两个
 * {@link RateLimiter} / {@link SessionStore} Bean，注入点必须靠 {@code @Qualifier}
 * 或 {@code @Primary} 才能选对——而「谁被选中」这件事藏在注解里，
 * 排查时得翻三个文件才能确认。改成在这里显式声明，开关与结果在同一个地方可见。
 *
 * <h2>为什么用 {@code @ConditionalOnProperty} 而不是 if-else 建 Bean</h2>
 *
 * <p>条件装配让「未选中的实现根本不进容器」，于是它也不会去碰
 * {@link StringRedisTemplate}——内存模式下即使 Redis 完全不可达、
 * 甚至连接工厂初始化失败，也不会因为没有使用者而影响启动。
 *
 * <p>条件的匹配用 {@code havingValue} 精确匹配，而不是「存在即启用」：
 * {@code harness.cache.type} 在 yml 里恒有值（默认 redis），
 * 所以真正需要判断的是<b>值</b>，不是有无。
 *
 * <h2>这里为什么不用 {@code matchIfMissing}</h2>
 *
 * <p>两个 Bean 的条件分别写 {@code havingValue="redis"} 与 {@code havingValue="memory"}，
 * {@code matchIfMissing=false}：当配置被写成非法值（如 {@code Memory}、{@code redis-cluster}）时
 * <b>两者都不会装配</b>，应用会在启动时因缺少 {@link RateLimiter} 而立即失败。
 * 这是刻意的——比起「悄悄用一个你以为没用上的实现」，启动就报错要安全得多。
 * 若希望非法值回落 redis，用 {@link HarnessProperties.Cache#effectiveType()} 做一层规范化即可，
 * 但那样会掩盖配置错误。
 */
@Slf4j
@Configuration
public class CacheBackendConfig {

    /** Redis 模式（默认）：限流与会话共享、可重启。 */
    @Configuration
    @ConditionalOnProperty(name = "harness.cache.type", havingValue = "redis", matchIfMissing = true)
    static class RedisBackend {

        @Bean
        public RateLimiter rateLimiter(StringRedisTemplate redis, HarnessProperties props) {
            return new RedisRateLimiter(redis, props);
        }

        @Bean
        public SessionStore sessionStore(StringRedisTemplate redis) {
            return new RedisSessionStore(redis);
        }
    }

    /** 内存模式：不依赖 Redis，但重启丢失登录态、不能多实例。 */
    @Configuration
    @ConditionalOnProperty(name = "harness.cache.type", havingValue = "memory")
    static class MemoryBackend {

        @Bean
        public RateLimiter rateLimiter(HarnessProperties props) {
            log.warn("[缓存] 限流使用进程内实现：重启会把限流额度刷满，且不跨实例共享");
            return new MemoryRateLimiter(props);
        }

        @Bean
        public SessionStore sessionStore() {
            log.warn("[缓存] 登录会话使用进程内实现：重启后所有人需重新登录，且不跨实例共享");
            return new MemorySessionStore();
        }
    }
}
