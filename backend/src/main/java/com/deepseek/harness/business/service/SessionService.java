package com.deepseek.harness.business.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.deepseek.harness.business.dao.MessageMapper;
import com.deepseek.harness.business.dao.SessionMapper;
import com.deepseek.harness.business.pojo.entity.ChatMessage;
import com.deepseek.harness.business.pojo.entity.ChatSession;
import com.deepseek.harness.business.pojo.vo.SessionVO;
import com.deepseek.harness.common.BizException;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.List;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

/** 会话服务。 */
@Service
@RequiredArgsConstructor
public class SessionService {

    private final SessionMapper sessionMapper;
    private final MessageMapper messageMapper;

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

    /** 新建会话，标题缺省时使用默认名。 */
    public SessionVO create(String title) {
        ChatSession session = new ChatSession();
        session.setTitle(title == null || title.isBlank() ? "新会话" : title.trim());
        session.setActive(false);
        session.setCreatedAt(LocalDateTime.now());
        session.setUpdatedAt(LocalDateTime.now());
        sessionMapper.insert(session);
        return toVO(session);
    }

    public SessionVO rename(Long id, String title) {
        ChatSession session = require(id);
        session.setTitle(title.trim());
        session.setUpdatedAt(LocalDateTime.now());
        sessionMapper.updateById(session);
        return toVO(session);
    }

    /** 删除会话及其全部消息。 */
    public void delete(Long id) {
        require(id);
        sessionMapper.deleteById(id);
        messageMapper.delete(new LambdaQueryWrapper<ChatMessage>().eq(ChatMessage::getSessionId, id));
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
                session.getTitle(),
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
