package com.deepseek.harness.config;

import com.deepseek.harness.business.config.HarnessProperties;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.autoconfigure.web.ServerProperties;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;

/**
 * 启动时的安全收敛告警：
 *
 * <ul>
 *   <li>监听范围非回环（0.0.0.0/::/显式网卡）且未配置 HARNESS_TOKEN 时打醒目告警——
 *       文件读写、命令执行等接口将可被局域网内任意方触达；
 *   <li>顺带提示令牌缺失时建议仅用于本机直连开发。
 * </ul>
 */
@Component
@RequiredArgsConstructor
@Slf4j
public class SecurityStartupWarnings {

    private final HarnessProperties harnessProperties;
    private final ServerProperties serverProperties;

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

    private boolean isLoopbackOnly() {
        java.net.InetAddress address = serverProperties.getAddress();
        if (address == null) {
            // 未指定 server.address = 监听全部网卡
            return false;
        }
        return address.isLoopbackAddress();
    }
}
