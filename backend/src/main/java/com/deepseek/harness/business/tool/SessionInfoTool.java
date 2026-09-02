package com.deepseek.harness.business.tool;

import com.deepseek.harness.business.pojo.entity.ChatSession;
import com.deepseek.harness.business.pojo.vo.ContextVO;
import com.deepseek.harness.business.pojo.vo.MessageVO;
import com.deepseek.harness.business.service.MessageService;
import com.deepseek.harness.business.service.SessionService;
import com.fasterxml.jackson.databind.JsonNode;
import java.util.List;
import java.util.Map;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

/** 信息类工具：查看当前会话基础信息。 */
@Component
@RequiredArgsConstructor
public class SessionInfoTool implements Tool {

    private final SessionService sessionService;
    private final MessageService messageService;

    @Override
    public String name() {
        return "session_info";
    }

    @Override
    public String description() {
        return "获取当前会话的基础信息（标题、消息条数、上下文占用）。需要了解会话上下文状态时使用。";
    }

    @Override
    public String capability() {
        return ToolRegistry.CAP_INFO;
    }

    @Override
    public Map<String, Object> parameters() {
        return Map.of("type", "object", "properties", Map.of(), "additionalProperties", false);
    }

    @Override
    public ToolResult execute(ToolContext ctx, JsonNode args) {
        if (ctx.sessionId() == null) {
            return ToolResult.error("当前无会话上下文");
        }
        try {
            ChatSession session = sessionService.require(ctx.sessionId());
            List<MessageVO> messages = messageService.listBySession(ctx.sessionId());
            ContextVO context = messageService.getContext(ctx.sessionId());
            long userTurns =
                    messages.stream().filter(m -> "user".equals(m.getRole())).count();
            String title = session.getTitle() == null || session.getTitle().isBlank() ? "（未命名）" : session.getTitle();
            String text = "当前会话信息：\n"
                    + "- 标题：" + title + "\n"
                    + "- 用户消息轮次：" + userTurns + " 轮\n"
                    + "- 上下文占用：" + context.getUsed() + "k / " + context.getTotal() + "k tokens\n"
                    + "- 会话 UUID：" + session.getUuid();
            return ToolResult.ok(text);
        } catch (Exception e) {
            return ToolResult.error("查询会话信息失败: " + e.getMessage());
        }
    }
}
