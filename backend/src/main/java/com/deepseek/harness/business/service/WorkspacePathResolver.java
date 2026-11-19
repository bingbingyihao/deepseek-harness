package com.deepseek.harness.business.service;

import com.deepseek.harness.business.dao.WorkspaceMapper;
import com.deepseek.harness.business.pojo.entity.ChatSession;
import com.deepseek.harness.business.pojo.entity.Workspace;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

/**
 * 工作目录路径解析。
 *
 * <p><b>为什么单独成类</b>：{@code ChatStreamService} 有两千多行、承担了 SSE 网关、
 * 工具循环、审批闸门、统计等多个职责，「取会话对应的工作目录」这类纯查询混在里面很难找。
 * 抽出来之后它只有一个依赖（{@code WorkspaceMapper}）和一个明确的契约，
 * 也便于单独构造测试。
 *
 * <p><b>为什么不抛异常</b>：调用方（打版本快照、导出、统计）都遵循「取不到就跳过」的原则——
 * 这些都是附加能力，不该让一次对话因为工作区记录缺失而失败。因此异常与空值一律返回
 * {@code null}，把「要不要处理」的决定权留给调用方。
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class WorkspacePathResolver {

    private final WorkspaceMapper workspaceMapper;

    /**
     * 取会话所属工作区的绝对路径。
     *
     * @return 未绑定工作区、记录不存在、或路径为空时返回 {@code null}
     */
    public String resolve(ChatSession session) {
        if (session == null) {
            return null;
        }
        return resolveById(session.getWorkspaceId());
    }

    /**
     * 按工作区 id 取路径。
     *
     * @return 工作区不存在或路径为空时返回 {@code null}
     */
    public String resolveById(Long workspaceId) {
        if (workspaceId == null) {
            return null;
        }
        try {
            Workspace workspace = workspaceMapper.selectById(workspaceId);
            if (workspace == null) {
                return null;
            }
            String path = workspace.getPath();
            return path == null || path.isBlank() ? null : path;
        } catch (Exception e) {
            // 数据库抖动不该让调用方连带失败（快照/导出都是附加能力）
            log.debug("解析工作区 {} 的路径失败: {}", workspaceId, e.getMessage());
            return null;
        }
    }

    /**
     * 批量取「工作区 id → 路径」映射（列表接口用）。
     *
     * <p>为什么要批量版：会话列表一次可能返回几十上百行，逐行 {@code selectById} 就是
     * 典型的 N+1 查询。一次 in 查询把所有工作区捞回来，再在内存里建索引。
     *
     * <p>查不到或无路径的工作区不进 Map，调用方按 {@code null} 处理。
     */
    public Map<Long, String> resolveAll(List<ChatSession> sessions) {
        // 用 HashMap 而不是 Map.of()：调用方会拿「可能为 null 的 workspaceId」直接 get，
        // 而不可变集合的 get(null) 会抛 NPE（未绑定工作区的会话就会踩到）。
        Map<Long, String> out = new java.util.HashMap<>();
        if (sessions == null || sessions.isEmpty()) {
            return out;
        }
        List<Long> ids = sessions.stream()
                .map(ChatSession::getWorkspaceId)
                .filter(java.util.Objects::nonNull)
                .distinct()
                .toList();
        if (ids.isEmpty()) {
            return out;
        }
        try {
            out.putAll(workspaceMapper.selectBatchIds(ids).stream()
                    .filter(w -> w.getPath() != null)
                    .collect(Collectors.toMap(Workspace::getId, Workspace::getPath, (a, b) -> a)));
        } catch (Exception e) {
            log.warn("批量读取工作区路径失败，本次不带工作区路径: {}", e.getMessage());
        }
        return out;
    }
}
