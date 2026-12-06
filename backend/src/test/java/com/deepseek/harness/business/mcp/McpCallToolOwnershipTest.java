package com.deepseek.harness.business.mcp;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.metadata.TableInfoHelper;
import com.deepseek.harness.business.config.HarnessProperties;
import com.deepseek.harness.business.dao.McpServerMapper;
import com.deepseek.harness.business.pojo.entity.McpServer;
import com.deepseek.harness.common.BizException;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.apache.ibatis.builder.MapperBuilderAssistant;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * MCP 工具调用的归属校验（本次隔离最关键的一处）。
 *
 * <p><b>为什么单独测这里</b>：MCP 工具名形如 {@code mcp__<serverId>__<tool>}，
 * 而模型完全可以凭空生成一个 {@code mcp__11__exec} —— 工作区里的恶意文件、
 * 或一次提示注入就能做到。
 *
 * <p>所以只过滤 {@code toolDefinitions}（可见性）是<b>不够</b>的：
 * 必须在这里再校验一次「这个 server 是不是你的」。
 * 这与「下载令牌要 scope」是同一类问题：<b>过滤可见性 ≠ 阻断访问</b>。
 */
class McpCallToolOwnershipTest {

    private static final Long ALICE = 7L;
    private static final Long BOB = 8L;

    private McpServerMapper serverMapper;

    private McpManager manager;

    @BeforeEach
    void setUp() {
        if (TableInfoHelper.getTableInfo(McpServer.class) == null) {
            TableInfoHelper.initTableInfo(new MapperBuilderAssistant(new MybatisConfiguration(), ""), McpServer.class);
        }
        serverMapper = mock(McpServerMapper.class);
        manager = new McpManager(serverMapper, new ObjectMapper(), new HarnessProperties());
    }

    private McpServer server(Long id, Long ownerId) {
        McpServer s = new McpServer();
        s.setId(id);
        s.setUserId(ownerId);
        s.setName("server-" + id);
        s.setTransport("stdio");
        s.setCommand("npx");
        s.setEnabled(1);
        return s;
    }

    /**
     * 用别人的 serverId 调工具 → 必须 404。
     *
     * <p>这条断言如果失效，等于「知道 id 就能用别人的 MCP 配置执行任意命令」。
     */
    @Test
    void 调用别人的MCP工具被拒绝() {
        when(serverMapper.selectById(11L)).thenReturn(server(11L, BOB));

        BizException e = assertThrows(
                BizException.class,
                () -> manager.callTool("mcp__11__exec", new ObjectMapper().createObjectNode(), ALICE));

        assertEquals(404, e.getCode(), "别人的 MCP Server 必须 404（403 会泄漏存在性）");
        assertTrue(
                !e.getMessage().contains("别人") && !e.getMessage().contains("无权"),
                "文案不该暴露「存在但不属于你」，实际=" + e.getMessage());
    }

    /** 历史无主配置（user_id = null）同样不可被普通用户调用。 */
    @Test
    void 调用历史无主MCP配置被拒绝() {
        when(serverMapper.selectById(12L)).thenReturn(server(12L, null));

        BizException e = assertThrows(
                BizException.class,
                () -> manager.callTool("mcp__12__exec", new ObjectMapper().createObjectNode(), ALICE));
        assertEquals(404, e.getCode());
    }

    /**
     * server 不存在 → 404（不区分「不存在」与「不是你的」，避免枚举）。
     */
    @Test
    void 不存在的server返回404() {
        when(serverMapper.selectById(99L)).thenReturn(null);

        BizException e = assertThrows(
                BizException.class,
                () -> manager.callTool("mcp__99__exec", new ObjectMapper().createObjectNode(), ALICE));
        assertEquals(404, e.getCode());
    }

    /** userId 为 null（无头运行/内部链路）时不校验归属——这是刻意的保守取向。 */
    @Test
    void 无用户上下文时不校验归属() {
        // 归属校验通过后会尝试真正连接；这里只验证「没被归属校验拦住」。
        // 用一个不存在的命令让它在连接阶段失败，从而与「归属被拒」区分开。
        when(serverMapper.selectById(13L)).thenReturn(server(13L, BOB));

        Exception e = assertThrows(
                Exception.class, () -> manager.callTool("mcp__13__exec", new ObjectMapper().createObjectNode(), null));

        // 关键：不是 BizException(404)。说明它已经越过归属校验，走到连接阶段。
        boolean blockedByOwnership = e instanceof BizException be && be.getCode() == 404;
        assertTrue(!blockedByOwnership, "userId 为 null 时不应被归属校验拦住，实际: " + e);
    }
}
