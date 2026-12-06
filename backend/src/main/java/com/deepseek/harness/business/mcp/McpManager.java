package com.deepseek.harness.business.mcp;

import com.deepseek.harness.business.config.HarnessProperties;
import com.deepseek.harness.business.dao.McpServerMapper;
import com.deepseek.harness.business.pojo.entity.McpServer;
import com.deepseek.harness.common.BizException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.annotation.PreDestroy;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * MCP 运行时管理器：为每个启用的 MCP Server 建立连接，
 * 把其工具动态注入对话工具列表（命名 mcp__{serverId}__{toolName}），并在模型调用时执行。
 *
 * <p>会话生命周期：配置增删改时由 {@link McpServerService} 回调 {@link #invalidate} 关闭旧连接；
 * 长时不用的会话由 {@link #reapIdleSessions} 定时回收，避免 stdio 子进程常驻。
 */
@Component
@RequiredArgsConstructor
@Slf4j
public class McpManager {

    private static final String TOOL_PREFIX = "mcp__";

    /** 会话空闲超过该时长（毫秒，30 分钟）即被定时任务回收关闭。 */
    private static final long IDLE_CLOSE_MS = 30L * 60 * 1000;

    private final McpServerMapper serverMapper;
    private final ObjectMapper objectMapper;
    private final HarnessProperties harnessProperties;

    /** serverId → 活跃连接（配置变更后按签名重建）。 */
    private final Map<Long, McpSession> sessions = new ConcurrentHashMap<>();

    private final Map<Long, String> signatures = new ConcurrentHashMap<>();

    /** serverId → 最近一次使用时间（毫秒），供空闲回收判断。 */
    private final Map<Long, Long> lastUsed = new ConcurrentHashMap<>();

    /**
     * 产出全部启用的 MCP Server 的 OpenAI tools 定义。
     * 单个 Server 连接/加载失败不影响其它 Server（记录日志并跳过）。
     */
    public List<Map<String, Object>> toolDefinitions(Long userId) {
        List<Map<String, Object>> defs = new ArrayList<>();
        var wrapper = new com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper<McpServer>();
        // 「我的」+ 历史全局（升级前的 MCP 配置是全局的，严格过滤会让老部署「工具全没了」）
        com.deepseek.harness.business.service.Ownership.owned(wrapper, McpServer::getUserId, userId);
        for (McpServer server : serverMapper.selectList(wrapper)) {
            if (server.getEnabled() == null || server.getEnabled() != 1) {
                continue;
            }
            try {
                McpSession session = session(server);
                touch(server.getId());
                for (McpSession.ToolDef tool : session.listTools()) {
                    Map<String, Object> fn = new LinkedHashMap<>();
                    fn.put("name", TOOL_PREFIX + server.getId() + "__" + tool.name());
                    fn.put(
                            "description",
                            (tool.description() == null || tool.description().isBlank() ? "MCP 工具" : tool.description())
                                    + "（来自 MCP Server：" + session.displayName() + "）");
                    fn.put("parameters", tool.parameters() == null ? Map.of() : tool.parameters());
                    Map<String, Object> def = new LinkedHashMap<>();
                    def.put("type", "function");
                    def.put("function", fn);
                    defs.add(def);
                }
            } catch (Exception e) {
                log.warn("MCP Server {} 工具加载失败，已跳过: {}", server.getName(), rootMessage(e));
            }
        }
        return defs;
    }

    /** 是否为 MCP 动态工具名。 */
    public boolean isMcpTool(String name) {
        return name != null && name.startsWith(TOOL_PREFIX);
    }

    /**
     * 执行 MCP 工具，返回纯文本结果。
     *
     * <p><b>必须校验 server 归属</b>，不能只靠 {@link #toolDefinitions} 过滤列表：
     * 工具名形如 {@code mcp__<serverId>__<tool>}，而模型完全可以凭空生成一个
     * {@code mcp__11__exec}（工作区里的恶意文件、或提示注入都能做到）。
     * 只过滤可见性 = 留了一个「知道 id 就能用」的后门。
     *
     * <p>这与「下载令牌要 scope」是同一类问题：<b>过滤可见性 ≠ 阻断访问</b>。
     *
     * @param userId 发起人；null 表示不校验归属（内部链路/无头运行，见 ToolContext#userId 的说明）
     */
    public String callTool(String fullName, JsonNode args, Long userId) {
        long serverId = serverIdOf(fullName);
        String toolName = toolNameOf(fullName);
        McpServer server = serverMapper.selectById(serverId);
        if (server == null) {
            throw new BizException(404, "MCP Server 不存在或已被删除: " + serverId);
        }
        com.deepseek.harness.business.service.Ownership.assertOwned(
                server.getUserId(), userId, "MCP Server 不存在或已被删除: " + serverId);
        if (server.getEnabled() == null || server.getEnabled() != 1) {
            throw new BizException(400, "MCP Server 已停用: " + server.getName());
        }
        McpSession session = session(server);
        touch(server.getId());
        return session.callTool(toolName, args);
    }

    /** 记录一次使用，刷新空闲回收的时间戳。 */
    private void touch(Long serverId) {
        lastUsed.put(serverId, System.currentTimeMillis());
    }

    /**
     * 配置变更（增/改/删/停用）后主动关闭并移除旧连接，
     * 由 {@link com.deepseek.harness.business.service.McpServerService} 在增删改后调用。
     */
    public void invalidate(Long serverId) {
        if (serverId == null) {
            return;
        }
        McpSession removed;
        synchronized (this) {
            removed = sessions.remove(serverId);
            signatures.remove(serverId);
        }
        lastUsed.remove(serverId);
        if (removed != null) {
            log.info("MCP Server {} 配置变更，已关闭旧会话", serverId);
            removed.close();
        }
    }

    /**
     * 定时回收长时间未使用的连接（stdio 子进程随之退出），
     * 避免删除/停用之外的场景长期驻留进程。每 10 分钟扫描一次。
     */
    @Scheduled(
            fixedDelayString = "${harness.mcp-idle-scan-ms:600000}",
            initialDelayString = "${harness.mcp-idle-scan-ms:600000}")
    public void reapIdleSessions() {
        long cutoff = System.currentTimeMillis() - IDLE_CLOSE_MS;
        for (Long serverId : new ArrayList<>(lastUsed.keySet())) {
            synchronized (this) {
                Long last = lastUsed.get(serverId);
                if (last == null || last >= cutoff) {
                    continue;
                }
                lastUsed.remove(serverId);
                McpSession removed = sessions.remove(serverId);
                signatures.remove(serverId);
                if (removed != null) {
                    log.info("MCP Server {} 空闲超过 30 分钟，已回收会话", serverId);
                    removed.close();
                }
            }
        }
    }

    private McpSession session(McpServer server) {
        String signature = signatureOf(server);
        String cached = signatures.get(server.getId());
        if (sessions.containsKey(server.getId()) && signature.equals(cached)) {
            return sessions.get(server.getId());
        }
        synchronized (this) {
            String again = signatures.get(server.getId());
            if (sessions.containsKey(server.getId()) && signature.equals(again)) {
                return sessions.get(server.getId());
            }
            McpSession previous = sessions.remove(server.getId());
            if (previous != null) {
                previous.close();
            }
            McpSession session = new McpSession(
                    server,
                    objectMapper,
                    harnessProperties.getMcpAllowedCommands(),
                    harnessProperties.getMcpAllowedHosts());
            sessions.put(server.getId(), session);
            signatures.put(server.getId(), signature);
            return session;
        }
    }

    private long serverIdOf(String fullName) {
        String rest = fullName.substring(TOOL_PREFIX.length());
        int sep = rest.indexOf("__");
        if (sep <= 0) {
            throw new BizException(400, "非法 MCP 工具名: " + fullName);
        }
        try {
            return Long.parseLong(rest.substring(0, sep));
        } catch (NumberFormatException e) {
            throw new BizException(400, "非法 MCP 工具名: " + fullName);
        }
    }

    private String toolNameOf(String fullName) {
        String rest = fullName.substring(TOOL_PREFIX.length());
        int sep = rest.indexOf("__");
        if (sep <= 0) {
            throw new BizException(400, "非法 MCP 工具名: " + fullName);
        }
        return rest.substring(sep + 2);
    }

    /** 配置签名：任一相关字段变化都会触发连接重建。 */
    private String signatureOf(McpServer server) {
        return String.join(
                "|",
                String.valueOf(server.getId()),
                server.getTransport(),
                server.getCommand(),
                server.getArgs(),
                server.getEnv(),
                server.getUrl(),
                server.getHeaders());
    }

    @PreDestroy
    public void closeAll() {
        sessions.values().forEach(McpSession::close);
        sessions.clear();
        signatures.clear();
        lastUsed.clear();
    }

    private String rootMessage(Throwable e) {
        String message = e.getMessage();
        return message == null || message.isBlank() ? e.getClass().getSimpleName() : message;
    }
}
