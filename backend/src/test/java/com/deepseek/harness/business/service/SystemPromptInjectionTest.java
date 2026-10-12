package com.deepseek.harness.business.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.baomidou.mybatisplus.core.conditions.Wrapper;
import com.deepseek.harness.business.dao.MessageMapper;
import com.deepseek.harness.business.pojo.entity.ChatMessage;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * 系统提示组装测试：确认内置能力说明确实进入了发给模型的消息序列。
 *
 * <p>提示词这条链路最容易「静默失效」——方法签名对、编译通过、测试全绿，但内容没被注入，
 * 模型自然也就不会按新约定做事。这里直接断言最终消息序列的首两帧。
 */
class SystemPromptInjectionTest {

    private MessageService service(List<ChatMessage> history) {
        MessageMapper mapper = mock(MessageMapper.class);
        when(mapper.selectList(any(Wrapper.class))).thenReturn(history);
        ProviderService providerService = mock(ProviderService.class);
        when(providerService.historyBudgetTokens()).thenReturn(100_000);
        return new MessageService(mapper, new ObjectMapper(), providerService);
    }

    private static ChatMessage userMessage(String content) {
        ChatMessage message = new ChatMessage();
        message.setId(1L);
        message.setRole("user");
        message.setContent(content);
        return message;
    }

    @Test
    void 消息序列前三帧为系统提示与内置能力清单() {
        List<Map<String, Object>> messages = service(List.of(userMessage("你好"))).buildLlmMessages(1L);

        assertEquals("system", messages.get(0).get("role"));
        assertEquals("system", messages.get(1).get("role"));
        String base = String.valueOf(messages.get(0).get("content"));
        String builtin = String.valueOf(messages.get(1).get("content"));

        assertTrue(base.contains("编程助手"), base);
        assertTrue(builtin.contains("内置能力清单"), builtin);
        // 六个功能都要在提示里出现，否则模型不知道有这个能力
        for (String keyword : List.of("安全检查", "单元测试", "功能测试", "提交", "代码优化", "修复")) {
            assertTrue(builtin.contains(keyword), "内置能力提示缺少「" + keyword + "」：" + builtin);
        }
        // 「非必要不触发」的约束必须写进提示
        assertTrue(builtin.contains("默认不主动触发"), builtin);
        assertTrue(builtin.contains("用户明确要求"), builtin);
        assertTrue(builtin.contains("编程任务"), builtin);
    }

    @Test
    void 内置能力提示不含用户消息且历史紧随其后() {
        List<Map<String, Object>> messages =
                service(List.of(userMessage("看看这个项目"))).buildLlmMessages(1L);

        assertEquals(3, messages.size());
        assertEquals("user", messages.get(2).get("role"));
        assertEquals("看看这个项目", messages.get(2).get("content"));
    }

    /** 提示应保持精简：细节放在 builtin_workflow 里按需加载，不常驻上下文。 */
    @Test
    void 内置能力提示保持精简不展开执行细节() {
        List<Map<String, Object>> messages = service(List.of(userMessage("hi"))).buildLlmMessages(1L);
        String builtin = String.valueOf(messages.get(1).get("content"));

        // 「执行要点」属于 playbook 内容，不应出现在常驻提示中
        assertFalse(builtin.contains("执行要点"), builtin);
        // 提示长度控制在合理范围（避免每轮都挤占大量上下文预算）
        assertTrue(builtin.length() < 4000, "内置能力提示过长：" + builtin.length() + " 字符");
    }
}
