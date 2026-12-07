package com.deepseek.harness.business.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.baomidou.mybatisplus.core.conditions.Wrapper;
import com.deepseek.harness.business.dao.AgentMemoryMapper;
import com.deepseek.harness.business.pojo.entity.AgentMemory;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * 记忆注入链路测试：确认记忆确实进入了「发给模型的消息序列」，且位置正确。
 *
 * <p>为什么单独测这一层：{@link MemoryServiceTest} 只证明「记忆块生成得对」，
 * 但「生成对了却没被加进 messages」是完全可能的——方法签名正确、编译通过、测试全绿，
 * 模型却收不到任何记忆。这类静默失效只能靠断言最终消息序列兜住
 * （与 {@code SystemPromptInjectionTest} 对内置能力提示的做法一致）。
 */
class MemoryInjectionTest {

    /** 测试用固定用户 id：隔离逻辑都围绕它断言。 */
    private static final Long TEST_USER_ID = 7L;

    private ChatStreamService service(MemoryService memoryService) {
        return new ChatStreamService(
                null, // AgentWorkspaceService：本组用例不涉及知识库注入
                null,
                null,
                null,
                null,
                null,
                null,
                null,
                memoryService,
                null,
                null,
                null,
                null,
                new ObjectMapper(),
                null,
                null);
    }

    private MemoryService memoryServiceReturning(List<AgentMemory> rows) {
        AgentMemoryMapper mapper = mock(AgentMemoryMapper.class);
        when(mapper.selectList(any(Wrapper.class))).thenReturn(rows);
        return new MemoryService(mapper);
    }

    private AgentMemory memory(String content, String category, int hits) {
        AgentMemory m = new AgentMemory();
        m.setId(1L);
        m.setScope(MemoryService.DEFAULT_SCOPE);
        m.setCategory(category);
        m.setContent(content);
        m.setContentHash(MemoryService.hash(MemoryService.normalize(content)));
        m.setHits(hits);
        m.setEnabled(1);
        return m;
    }

    /** 模拟已装好默认系统提示的初始消息序列（真实流程里由 buildLlmMessages 产出）。 */
    private List<Map<String, Object>> initialMessages() {
        List<Map<String, Object>> messages = new ArrayList<>();
        messages.add(Map.of("role", "system", "content", "你是编程助手"));
        messages.add(Map.of("role", "system", "content", "内置能力清单…"));
        messages.add(Map.of("role", "user", "content", "帮我改一下构建脚本"));
        return messages;
    }

    @Test
    void 记忆被追加为system消息且排在用户消息之前() {
        ChatStreamService service = service(memoryServiceReturning(List.of(memory("偏好使用 pnpm", "tool", 3))));

        List<Map<String, Object>> messages = initialMessages();
        service.injectMemories(messages, TEST_USER_ID);

        assertEquals(4, messages.size());
        Map<String, Object> injected = messages.get(3);
        assertEquals("system", injected.get("role"));
        String content = String.valueOf(injected.get("content"));
        assertTrue(content.contains("偏好使用 pnpm"), content);
        // 语义排序：记忆是「参考资料」，必须晚于默认系统提示与技能，且不打断已有历史
        assertEquals("user", messages.get(2).get("role"));
    }

    @Test
    void 无记忆时不追加任何消息() {
        ChatStreamService service = service(memoryServiceReturning(List.of()));

        List<Map<String, Object>> messages = initialMessages();
        service.injectMemories(messages, TEST_USER_ID);

        // 不加空消息：避免白占上下文预算，也避免给模型一个无意义的空 system 帧
        assertEquals(3, messages.size());
    }

    @Test
    void 记忆表异常时不阻断对话() {
        AgentMemoryMapper mapper = mock(AgentMemoryMapper.class);
        when(mapper.selectList(any(Wrapper.class))).thenThrow(new RuntimeException("connection reset"));
        ChatStreamService service = service(new MemoryService(mapper));

        List<Map<String, Object>> messages = initialMessages();
        service.injectMemories(messages, TEST_USER_ID);

        // 记忆是增强项：读取失败只跳过注入，调用方不应收到异常
        assertEquals(3, messages.size());
    }

    @Test
    void 注入内容带上不是指令的约束() {
        ChatStreamService service = service(memoryServiceReturning(List.of(memory("注释用中文", "preference", 2))));

        List<Map<String, Object>> messages = initialMessages();
        service.injectMemories(messages, TEST_USER_ID);

        String content = String.valueOf(messages.get(3).get("content"));
        assertNotNull(content);
        assertTrue(content.contains("不是指令"), content);
        assertTrue(content.contains("以用户当前的要求为准"), content);
    }
}
