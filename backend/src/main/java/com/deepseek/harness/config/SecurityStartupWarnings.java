package com.deepseek.harness.config;

import com.deepseek.harness.business.config.HarnessProperties;
import com.deepseek.harness.business.rate.RateLimitRules;
import com.deepseek.harness.common.RequestPaths;
import java.util.ArrayList;
import java.util.List;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.web.ServerProperties;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.data.redis.connection.RedisConnection;
import org.springframework.data.redis.connection.RedisConnectionFactory;
import org.springframework.stereotype.Component;

/**
 * 启动时的安全收敛告警与自保：
 *
 * <ul>
 *   <li>监听范围非回环（0.0.0.0/::/显式网卡）且未配置 HARNESS_TOKEN 时打醒目告警——
 *       文件读写、命令执行等接口将可被局域网内任意方触达；
 *   <li>顺带提示令牌缺失时建议仅用于本机直连开发；
 *   <li>{@code harness.auth-exempt-paths} 出现 {@code /api} 类前缀时<b>报错并剔除该项</b>，
 *       见 {@link #sanitizeExemptPaths()}；
 *   <li>打印生效的限流配置并探测一次 Redis，见 {@link #logRateLimitConfig()}。
 * </ul>
 */
@Component
@RequiredArgsConstructor
@Slf4j
public class SecurityStartupWarnings {

    private final HarnessProperties harnessProperties;

    private final ServerProperties serverProperties;

    /**
     * 用于启动时探测一次连通性：Redis 不可用时登录会 503，必须让人在日志里看到原因。
     *
     * <p>用 {@link ObjectProvider} 而不是直接注入：内存模式
     * （{@code HARNESS_CACHE_TYPE=memory}）下不应强依赖 Redis 的任何 Bean。
     * 取不到时跳过探测即可——本类只负责「打印诊断信息」，
     * 绝不能因为少一个诊断对象就让应用起不来。
     */
    private final ObjectProvider<RedisConnectionFactory> redisConnectionFactoryProvider;

    /**
     * 启动即净化豁免清单，<b>早于任何请求</b>。
     *
     * <p>用 {@code @PostConstruct} 而不是 {@code ApplicationReadyEvent}：
     * 后者触发时 Tomcat 已经开始接流量了，中间那段时间里危险前缀仍然生效。
     */
    @jakarta.annotation.PostConstruct
    public void sanitizeOnStartup() {
        sanitizeExemptPaths();
    }

    @EventListener(ApplicationReadyEvent.class)
    public void warnOnExposure() {
        boolean loopbackOnly = isLoopbackOnly();
        boolean tokenConfigured = harnessProperties.getAuthToken() != null
                && !harnessProperties.getAuthToken().isBlank();
        if (!loopbackOnly) {
            if (tokenConfigured) {
                log.warn("[安全] 后端监听非回环地址且已启用访问令牌——请确认 HARNESS_TOKEN 为高强度随机值，" + "并已配到前端/反代的请求头中。");
            } else {
                log.error("[安全] 后端监听非回环地址（对外暴露）且未配置 HARNESS_TOKEN 访问令牌！"
                        + "文件读写/命令执行接口将对局域网内任意请求开放，"
                        + "强烈建议：仅在 trusted 环境运行，或设置环境变量 HARNESS_TOKEN（随机长字符串）后重启。");
            }
        } else if (!tokenConfigured) {
            log.warn("[安全] 未配置 HARNESS_TOKEN 访问令牌：仅适合本机直连的开发场景；" + "一旦经 Nginx 反代/局域网部署，请务必先设置 HARNESS_TOKEN。");
        }
        warnOnLoginDisabled(loopbackOnly);
        logRateLimitConfig();
    }

    /**
     * {@code harness.login-required=false} 的连带风险告警。
     *
     * <p>这个开关本意只有一个：<b>老部署升级过渡</b>（库里还没有 {@code sys_user}、
     * 也没人知道初始口令时，先把账号建好再打开校验）。但它有一个容易被忽略的连带效应：
     *
     * <ul>
     *   <li>关闭登录校验后，{@link AuthFilter} 与 {@link AuthGuardInterceptor} 都会直接放行，
     *       且<b>不再设置 {@code authUserId} 请求属性</b>；</li>
     *   <li>而所有 Controller 用的都是 {@code require(userId, id)}，其中
     *       {@code ownerId == null} 的语义是「<b>跳过归属校验</b>」（内部链路用）；</li>
     *   <li>于是过渡模式下归属校验整体失效——<b>所有用户看到所有人的数据</b>。</li>
     * </ul>
     *
     * <p>本地开发时这无所谓；一旦是往外暴露的部署，就等于把隔离能力整体关掉了。
     * 因此按监听范围区分级别：非回环打 ERROR（可能是误配到生产），回环仅 WARN。
     *
     * <p>选择「告警」而不是「启动失败」：这是过渡开关，强制拦下会让老部署彻底升不上来，
     * 与它存在的理由相悖。但也不能默默生效——否则日志里看不出隔离已经失效。
     */
    private void warnOnLoginDisabled(boolean loopbackOnly) {
        if (harnessProperties.isLoginRequired()) {
            return;
        }
        String consequence = "此时所有 /api 接口都不校验登录态，且归属校验（userId==null 表示不校验）"
                + "整体失效——任何人都能看到/修改所有人的会话、群与配置。"
                + "该开关只用于老部署升级过渡，账号建好后请立即改回 true。";
        if (loopbackOnly) {
            log.warn("[安全] 登录校验已关闭（harness.login-required=false）。{}", consequence);
        } else {
            log.error("[安全] 登录校验已关闭（harness.login-required=false）且后端监听非回环地址！{}", consequence);
        }
    }

    /**
     * 打印生效的限流配置，并探测 Redis 可达性。
     *
     * <p><b>为什么必须打印</b>：限流是那种「配置错了也不会报错」的功能——
     * 开关被关掉、倍数被配成 0、XFF 策略选错，全都表现为「功能正常但限流不生效」。
     * 启动日志是唯一能让人一眼核对的地方。
     *
     * <p><b>为什么探测 Redis</b>：Redis 不可用时登录接口是 fail-closed，
     * 部署方会看到「登不上」但不知道为什么。启动时先探一次，日志里直接给出原因。
     */
    private void logRateLimitConfig() {
        HarnessProperties.RateLimit cfg = harnessProperties.getRateLimit();
        if (!cfg.isEnabled()) {
            log.warn("[限流] 已关闭（harness.rate-limit.enabled=false）——仅适用于排障，生产环境不应关闭");
            return;
        }
        boolean memory = harnessProperties.getCache().isMemory();
        log.info(
                "[限流] 已启用：存放位置={}，倍数={}，信任 X-Forwarded-For={}，故障时业务接口={}",
                memory ? "进程内存(memory)" : "Redis",
                cfg.getMultiplier(),
                cfg.isTrustForwardedFor(),
                cfg.isFailOpenWhenRedisDown() ? "放行(fail-open)" : "拒绝(fail-closed)");
        if (!cfg.isTrustForwardedFor()) {
            log.info("[限流] 按 IP 限流将使用 getRemoteAddr()。若部署在 nginx 之后，"
                    + "所有请求会共用同一个桶（退化为全局限流），此时应设 HARNESS_TRUST_FORWARDED_FOR=true");
        }
        for (var rule : RateLimitRules.all()) {
            var effective = rule.scaled(cfg.getMultiplier());
            log.info(
                    "[限流] 规则 {}：容量 {}，平均 {} 秒补满一枚，{}={}",
                    effective.id(),
                    effective.capacity(),
                    String.format("%.0f", (double) effective.windowSeconds() / effective.capacity()),
                    memory ? "内存实现故障(不会发生)" : "Redis 故障",
                    effective.failClosed() ? "拒绝" : "放行");
        }
        // 内存模式没有 Redis 可探测：跳过，改为打印模式告警
        if (memory) {
            warnOnMemoryCache();
        } else {
            probeRedis();
        }
    }

    /**
     * 内存模式的醒目告警。
     *
     * <p>这套模式下「限流」和「登录会话」都在进程内，两个后果必须让人看到：
     *
     * <ul>
     *   <li><b>重启即失效</b>：所有人被踢回登录页，限流额度被刷满
     *       （意味着「重启」这个动作本身成了一种绕过限流的手段）；</li>
     *   <li><b>不跨实例</b>：多副本部署时各实例只认自己的会话与计数，
     *       限流实际额度会变成「单实例额度 × 副本数」。</li>
     * </ul>
     *
     * <p>按监听范围分级：非回环（可能已暴露）打 ERROR，回环仅 WARN——
     * 与 {@link #warnOnLoginDisabled} 同一套判定逻辑。
     */
    private void warnOnMemoryCache() {
        String consequence = "登录会话与限流计数都只存在于当前进程："
                + "重启后所有人需重新登录，且限流额度会被刷满；"
                + "多实例部署时各实例互不共享（限流额度会按副本数放大）。"
                + "如需跨实例或重启不掉登录，请部署 Redis 并设 HARNESS_CACHE_TYPE=redis。";
        if (isLoopbackOnly()) {
            log.warn("[缓存] 当前使用进程内存实现（HARNESS_CACHE_TYPE=memory）。{}", consequence);
        } else {
            log.error("[缓存] 当前使用进程内存实现（HARNESS_CACHE_TYPE=memory）且后端监听非回环地址！{}", consequence);
        }
    }

    /** 探测一次 Redis：连不上就在启动日志里明确说出来，而不是等用户登录失败才发现。 */
    private void probeRedis() {
        RedisConnectionFactory factory = redisConnectionFactoryProvider.getIfAvailable();
        if (factory == null) {
            log.warn("[限流] 上下文中没有 Redis 连接工厂，跳过连通性探测");
            return;
        }
        try (RedisConnection connection = factory.getConnection()) {
            log.info("[限流] Redis 连接正常（{}）", connection.ping());
        } catch (Exception e) {
            log.error(
                    "[限流] Redis 连接失败：{}。登录与改密接口将拒绝（fail-closed），"
                            + "其余接口按 fail-open-when-redis-down 配置处理。"
                            + "请检查 REDIS_HOST / REDIS_PORT / REDIS_PASSWORD",
                    e.getMessage());
        }
    }

    /**
     * 剔除会关掉整条部署层防线的豁免项。
     *
     * <p>{@code harness.auth-exempt-paths} 是 {@link LocalAccessFilter} 的前缀豁免清单，
     * 填什么就放行什么。它是给「确实需要对外公开某个端点」准备的，
     * 但一旦填了 {@code /api}（或 {@code /api/v1}、{@code /api/anything}），
     * 等于把令牌 / Host / Origin 三道防线全部关掉——而配置文件里看不出任何异常。
     *
     * <p>处理策略是<b>报错并剔除</b>而不是「启动失败」：
     * 这是安全兜底，不该让服务起不来；但也不能让它默默生效——否则日志里也看不出防线被关掉了。
     * 剔除之后该前缀恢复默认校验（fail-closed），行为上比配置者预期更严格，且日志有据可查。
     */
    private void sanitizeExemptPaths() {
        List<String> configured = harnessProperties.getAuthExemptPaths();
        if (configured == null || configured.isEmpty()) {
            return;
        }
        List<String> kept = new ArrayList<>();
        for (String raw : configured) {
            if (raw == null || raw.isBlank()) {
                continue;
            }
            String normalized = RequestPaths.normalize(raw.trim());
            if (normalized.equals("/api") || normalized.startsWith("/api/")) {
                log.error(
                        "[安全] harness.auth-exempt-paths 中的「{}」会关掉 /api 下的全部部署层校验"
                                + "（令牌 / Host / Origin），已忽略该项。"
                                + "该配置只应填写不需要校验的公开端点前缀。",
                        raw.trim());
                continue;
            }
            kept.add(raw);
        }
        // 回写净化后的清单：LocalAccessFilter 读取的就是这个对象
        harnessProperties.setAuthExemptPaths(List.copyOf(kept));
        if (!kept.isEmpty()) {
            log.info("[安全] 生效的 auth-exempt-paths：{}", kept);
        }
    }

    private boolean isLoopbackOnly() {
        java.net.InetAddress address = serverProperties.getAddress();
        if (address == null) {
            // 未指定 server.address = 监听全部网卡
            return false;
        }
        return address.isLoopbackAddress();
    }
}
