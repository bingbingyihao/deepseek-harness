package com.deepseek.harness.business.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.deepseek.harness.business.dao.MessageMapper;
import com.deepseek.harness.business.dao.SessionMapper;
import com.deepseek.harness.business.dao.WorkspaceMapper;
import com.deepseek.harness.business.pojo.entity.ChatMessage;
import com.deepseek.harness.business.pojo.entity.ChatSession;
import com.deepseek.harness.business.pojo.entity.Workspace;
import com.deepseek.harness.business.pojo.vo.SessionVO;
import com.deepseek.harness.common.BizException;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.List;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

/** 会话服务。 */
@Service
@RequiredArgsConstructor
public class SessionService {

    private final SessionMapper sessionMapper;
    private final MessageMapper messageMapper;
    private final WorkspaceMapper workspaceMapper;
    private final WorkspaceService workspaceService;

    /** 会话列表（按更新时间倒序，可选的按工作区过滤）。 */
    public List<SessionVO> list(Long workspaceId) {
        LambdaQueryWrapper<ChatSession> wrapper =
                new LambdaQueryWrapper<ChatSession>().orderByDesc(ChatSession::getUpdatedAt);
        if (workspaceId != null) {
            wrapper.eq(ChatSession::getWorkspaceId, workspaceId);
        }
        return sessionMapper.selectList(wrapper).stream().map(this::toVO).toList();
    }

    public SessionVO get(Long id) {
        return toVO(require(id));
    }

    /** 按 uuid 查询会话（URL 中的会话标识）。 */
    public SessionVO getByUuid(String uuid) {
        ChatSession session =
                sessionMapper.selectOne(new LambdaQueryWrapper<ChatSession>().eq(ChatSession::getUuid, uuid));
        if (session == null) {
            throw new BizException(404, "会话不存在");
        }
        return toVO(session);
    }

    /**
     * 新建会话。
     *
     * <p>传入文件夹绝对路径时，按路径复用/自动创建工作区并绑定到该会话；
     * 标题缺省时存空字符串（未命名），首次对话时由 {@link #onMessage} 自动用第一条消息命名。
     */
    public SessionVO create(String title, String path) {
        ChatSession session = new ChatSession();
        session.setUuid(UUID.randomUUID().toString());
        session.setTitle(title == null ? "" : title.trim());
        session.setWorkspaceId(resolveWorkspaceId(path));
        session.setActive(false);
        session.setCreatedAt(LocalDateTime.now());
        session.setUpdatedAt(LocalDateTime.now());
        sessionMapper.insert(session);
        return toVO(session);
    }

    /** 为新会话绑定工作区文件夹（按路径复用），返回工作区 id。 */
    private Long resolveWorkspaceId(String path) {
        if (path == null || path.isBlank()) {
            return null;
        }
        Workspace workspace = workspaceService.findOrCreateByPath(path);
        return workspace.getId();
    }

    /**
     * 给已存在但尚未绑定工作区的会话绑定文件夹。
     *
     * <p>仅用于补绑旧数据：新会话在创建时就通过 path 完成了绑定。
     * 若替换了旧工作区且旧工作区不再有任何会话，则一并清理旧工作区记录。
     */
    public SessionVO bindWorkspace(Long id, String path) {
        ChatSession session = require(id);
        Long oldWorkspaceId = session.getWorkspaceId();
        Long newWorkspaceId = resolveWorkspaceId(path);
        session.setWorkspaceId(newWorkspaceId);
        session.setUpdatedAt(LocalDateTime.now());
        sessionMapper.updateById(session);
        if (oldWorkspaceId != null && !oldWorkspaceId.equals(newWorkspaceId)) {
            cleanupWorkspaceIfOrphan(oldWorkspaceId);
        }
        return toVO(session);
    }

    /**
     * 会话收到新消息后的更新：
     *
     * <ul>
     *   <li>若会话尚未命名（标题为空或默认占位），自动取用户第一条消息的首行作为标题；
     *   <li>刷新 updated_at，让列表按最近活跃排序。
     * </ul>
     */
    public void onMessage(Long id, String content) {
        ChatSession session = require(id);
        if (session.getTitle() == null || session.getTitle().isBlank() || "新会话".equals(session.getTitle())) {
            String title = summarize(content);
            if (!title.isBlank()) {
                session.setTitle(title);
            }
        }
        session.setUpdatedAt(LocalDateTime.now());
        sessionMapper.updateById(session);
    }

    /** 取首行并截断到 20 字作为会话标题。 */
    private String summarize(String text) {
        if (text == null || text.isBlank()) return "";
        String line = text.lines().findFirst().orElse(text).trim();
        return line.length() > 20 ? line.substring(0, 20) + "…" : line;
    }

    public SessionVO rename(Long id, String title) {
        ChatSession session = require(id);
        session.setTitle(title.trim());
        session.setUpdatedAt(LocalDateTime.now());
        sessionMapper.updateById(session);
        return toVO(session);
    }

    /**
     * 删除会话及其全部消息。
     *
     * <p>工作区跟随会话：若该会话所属工作区不再有任何会话，则一并删除该工作区记录。
     */
    public void delete(Long id) {
        ChatSession session = require(id);
        Long workspaceId = session.getWorkspaceId();
        sessionMapper.deleteById(id);
        messageMapper.delete(new LambdaQueryWrapper<ChatMessage>().eq(ChatMessage::getSessionId, id));
        if (workspaceId != null) {
            cleanupWorkspaceIfOrphan(workspaceId);
        }
    }

    /** 工作区没有任何会话时删除该工作区（工作区由会话承载）。 */
    private void cleanupWorkspaceIfOrphan(Long workspaceId) {
        Long remain = sessionMapper.selectCount(
                new LambdaQueryWrapper<ChatSession>().eq(ChatSession::getWorkspaceId, workspaceId));
        if (remain == 0) {
            workspaceMapper.deleteById(workspaceId);
        }
    }

    public ChatSession require(Long id) {
        ChatSession session = sessionMapper.selectById(id);
        if (session == null) {
            throw new BizException(404, "会话不存在");
        }
        return session;
    }

    private SessionVO toVO(ChatSession session) {
        return new SessionVO(
                session.getId(),
                session.getUuid(),
                session.getTitle(),
                session.getWorkspaceId(),
                session.getActive(),
                relativeTime(session.getUpdatedAt()),
                session.getUpdatedAt());
    }

    /** 相对时间展示文本（刚刚 / N 分钟前 / N 小时前 / N 天前 / 上周）。 */
    private String relativeTime(LocalDateTime time) {
        long minutes = Duration.between(time, LocalDateTime.now()).toMinutes();
        if (minutes < 1) return "刚刚";
        if (minutes < 60) return minutes + " 分钟前";
        long hours = minutes / 60;
        if (hours < 24) return hours + " 小时前";
        long days = hours / 24;
        if (days < 7) return days + " 天前";
        return "上周";
    }
}
