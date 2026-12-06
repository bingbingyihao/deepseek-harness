package com.deepseek.harness.config;

import com.deepseek.harness.business.config.HarnessProperties;
import com.deepseek.harness.common.RequestPaths;
import java.util.List;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.autoconfigure.web.ServerProperties;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;

/**
 * 启动时的安全收敛告警与自保：
 *
 * <ul>
 *   <li>监听范围非回环（0.0.0.0/::/显式网卡）且未配置 HARNESS_TOKEN 时打醒目告警——
 *       文件读写、命令执行等接口将可被局域网内任意方触达；
 *   <li>顺带提示令牌缺失时建议仅用于本机直连开发；
 *   <li>{@code harness.auth-exempt-paths} 出现 {@code /api} 类前缀时<b>报错并剔除该项</b>，
 *       见 {@link #sanitizeExemptPaths()}。
 * </ul>
 */
@Component
@RequiredArgsConstructor
@Slf4j
public class SecurityStartupWarnings {

    private final HarnessProperties harnessProperties;
    private final ServerProperties serverProperties;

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
        List<String> kept = new java.util.ArrayList<>();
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
