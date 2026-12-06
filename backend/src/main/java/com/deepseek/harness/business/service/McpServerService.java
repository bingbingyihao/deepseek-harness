package com.deepseek.harness.business.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.deepseek.harness.business.dao.McpServerMapper;
import com.deepseek.harness.business.mcp.McpManager;
import com.deepseek.harness.business.pojo.entity.McpServer;
import com.deepseek.harness.business.pojo.vo.McpServerVO;
import com.deepseek.harness.common.BizException;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.List;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;

/** MCP Server 配置服务（设置-MCP）。 */
@Service
@RequiredArgsConstructor
public class McpServerService {

    private final McpServerMapper mapper;
    private final ObjectMapper objectMapper;
    private final McpManager mcpManager;

    /** 我的 MCP 配置（设置页）。 */
    public List<McpServerVO> list(Long userId) {
        LambdaQueryWrapper<McpServer> wrapper = new LambdaQueryWrapper<>();
        Ownership.mine(wrapper, McpServer::getUserId, userId);
        return mapper.selectList(wrapper.orderByAsc(McpServer::getId)).stream()
                .map(this::toVO)
                .toList();
    }

    /** 启用的 MCP Server（运行时按此列表建立连接并注入工具）。 */
    /** 启用的 MCP Server（我的 + 历史全局，见 Ownership#owned）。 */
    public List<McpServer> listEnabled(Long userId) {
        LambdaQueryWrapper<McpServer> wrapper = new LambdaQueryWrapper<>();
        Ownership.owned(wrapper, McpServer::getUserId, userId);
        return mapper.selectList(wrapper.eq(McpServer::getEnabled, 1).orderByAsc(McpServer::getId));
    }

    public McpServerVO create(McpServer server, Long userId) {
        // 归属由服务端写入，不接受请求体里的 userId
        server.setUserId(userId);
        validate(server);
        if (server.getEnabled() == null) server.setEnabled(1);
        if (server.getTransport() == null || server.getTransport().isBlank()) {
            server.setTransport("stdio");
        }
        mapper.insert(server);
        return toVO(server);
    }

    public McpServerVO update(Long id, McpServer patch, Long userId) {
        McpServer server = require(id, userId);
        if (patch.getName() != null) server.setName(patch.getName());
        if (patch.getTransport() != null) server.setTransport(patch.getTransport());
        if (patch.getCommand() != null) server.setCommand(patch.getCommand());
        if (patch.getArgs() != null) server.setArgs(patch.getArgs());
        if (patch.getEnv() != null) server.setEnv(patch.getEnv());
        if (patch.getUrl() != null) server.setUrl(patch.getUrl());
        if (patch.getHeaders() != null) server.setHeaders(patch.getHeaders());
        if (patch.getEnabled() != null) server.setEnabled(patch.getEnabled());
        validate(server);
        mapper.updateById(server);
        // 配置/启用状态变化后让旧连接（含 stdio 子进程）尽快重建
        mcpManager.invalidate(id);
        return toVO(server);
    }

    public void delete(Long id, Long userId) {
        require(id, userId);
        mapper.deleteById(id);
        // 删除后关闭仍驻留的 stdio/http 会话，避免孤儿子进程
        mcpManager.invalidate(id);
    }

    /**
     * 取一条属于该用户的 MCP 配置；不属于时抛 404（不是 403）。
     *
     * <p>设置页的所有读写入口都必须用它。
     */
    public McpServer require(Long id, Long userId) {
        McpServer server = require(id);
        Ownership.assertOwned(server.getUserId(), userId, "MCP Server 不存在: " + id);
        return server;
    }

    /** 取实体（不做归属校验；调用方须自行确认归属，见 {@link #require(Long, Long)}）。 */
    public McpServer require(Long id) {
        if (id == null) {
            throw new BizException(400, "缺少 MCP Server id");
        }
        McpServer server = mapper.selectById(id);
        if (server == null) {
            throw new BizException(404, "MCP Server 不存在: " + id);
        }
        return server;
    }

    /** 实体 → 视图：env / headers 明文不回传，仅标记是否已配置。 */
    private McpServerVO toVO(McpServer server) {
        McpServerVO vo = new McpServerVO();
        vo.setId(server.getId());
        vo.setName(server.getName());
        vo.setTransport(server.getTransport());
        vo.setCommand(server.getCommand());
        vo.setArgs(server.getArgs());
        vo.setUrl(server.getUrl());
        vo.setEnabled(server.getEnabled() != null && server.getEnabled() == 1);
        vo.setEnvConfigured(StringUtils.hasText(server.getEnv()));
        vo.setHeadersConfigured(StringUtils.hasText(server.getHeaders()));
        return vo;
    }

    private void validate(McpServer server) {
        if (server.getName() == null || server.getName().isBlank()) {
            throw new BizException(400, "请输入 MCP Server 名称");
        }
        String transport = server.getTransport() == null ? "stdio" : server.getTransport();
        if ("stdio".equals(transport)) {
            if (server.getCommand() == null || server.getCommand().isBlank()) {
                throw new BizException(400, "stdio 类型必须填写启动命令（如 npx）");
            }
        } else if ("http".equals(transport)) {
            if (server.getUrl() == null || server.getUrl().isBlank()) {
                throw new BizException(400, "http 类型必须填写端点地址（URL）");
            }
        } else {
            throw new BizException(400, "transport 仅支持 stdio / http");
        }
        parseJsonIfPresent(server.getArgs(), "参数(args)");
        parseJsonIfPresent(server.getEnv(), "环境变量(env)");
        parseJsonIfPresent(server.getHeaders(), "请求头(headers)");
    }

    /** args 需为 JSON 数组、env/headers 需为 JSON 对象；仅在填写时做格式校验。 */
    private void parseJsonIfPresent(String json, String label) {
        if (json == null || json.isBlank()) {
            return;
        }
        try {
            if (objectMapper.readTree(json).isArray()
                    || objectMapper.readTree(json).isObject()) {
                return;
            }
            throw new BizException(400, label + " 必须为 JSON 数组或对象");
        } catch (JsonProcessingException e) {
            throw new BizException(400, label + " 不是合法的 JSON: " + e.getMessage());
        }
    }
}
