package com.deepseek.harness.business.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.baomidou.mybatisplus.core.conditions.Wrapper;
import com.deepseek.harness.business.dao.MessageColumnLimits;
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
        // 列容量用固定值：这里只验证提示组装，不涉及真实落库
        // 未绑定服务器（serverIdOf 返回 null）时不注入远程纪律提示，保持既有断言不变
        SessionService sessionService = mock(SessionService.class);
        when(sessionService.serverIdOf(any())).thenReturn(null);
        return new MessageService(
                mapper,
                new ObjectMapper(),
                providerService,
                MessageColumnLimits.fixed(Map.of()),
                sessionService,
                mock(RemoteServerService.class));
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

    /**
     * 大内容分段约定必须真的进入消息序列。
     *
     * <p>这条提示是「工具参数过大导致本轮中断」的第一道防线：模型看不到它，就会继续在一次
     * write_file 里塞整份大文件，然后由后端的截断兜底去收拾（内容被截、体验受损）。
     */
    @Test
    void 系统提示包含大文件分段写入约定() {
        List<Map<String, Object>> messages = service(List.of(userMessage("你好"))).buildLlmMessages(1L);
        String hint = String.valueOf(messages.get(2).get("content"));

        assertEquals("system", messages.get(2).get("role"));
        assertTrue(hint.contains("append=true"), hint);
        assertTrue(hint.contains("分段"), hint);
        // 读取侧也要给分段方式，否则大文件读取同样会把上下文灌爆
        assertTrue(hint.contains("offset"), hint);
    }

    @Test
    void 内置能力提示不含用户消息且历史紧随其后() {
        List<Map<String, Object>> messages =
                service(List.of(userMessage("看看这个项目"))).buildLlmMessages(1L);

        assertEquals(4, messages.size());
        assertEquals("user", messages.get(3).get("role"));
        assertEquals("看看这个项目", messages.get(3).get("content"));
    }
}
