package com.deepseek.harness.business.config;

import java.util.List;
import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

/** 本地服务安全配置（application.yml 中 harness.*），用于收敛本机高权限 API 的暴露面。 */
@Data
@Component
@ConfigurationProperties(prefix = "harness")
public class HarnessProperties {

    /** 本地访问令牌：配置后所有 /api 请求须携带 X-Harness-Token 请求头；留空表示不校验（开发模式）。 */
    private String authToken = "";

    /** 允许的 Host（主机名，不含端口）；仅对来自回环地址的请求生效，用于防 DNS Rebinding。 */
    private List<String> allowedHosts = List.of("localhost", "127.0.0.1", "::1");

    /** CORS 允许的跨域来源（精确匹配，禁止通配）。 */
    private List<String> corsAllowedOrigins = List.of(
            "http://localhost:5173", "http://127.0.0.1:5173", "http://localhost:48037", "http://127.0.0.1:48037");

    /** MCP stdio 允许的启动命令（可执行文件名，忽略大小写与 .exe/.cmd 等扩展名）。 */
    private List<String> mcpAllowedCommands = List.of(
            "npx", "node", "npm", "python", "python3", "uvx", "uv", "deno", "bun", "java", "git", "sh", "bash",
            "docker");
    /**
     * MCP Streamable HTTP 允许访问的主机白名单（不含端口，忽略大小写）。
     *
     * <p>不在白名单内的主机一律按 SSRF 规则拦截内网/回环/保留地址（与图片识别同一套判定，见 PublicHostGuard）。
     * 默认放行本机（本机自建 MCP Server 是常见用法），如需访问其他内网地址请显式加入本列表。
     */
    private List<String> mcpAllowedHosts = List.of("localhost", "127.0.0.1", "::1");

    /** run_command / 后台进程子进程在基础白名单之外额外继承的宿主环境变量名（默认不追加）。 */
    private List<String> commandEnvAllowKeys = List.of();
}
