package com.deepseek.harness.business.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.deepseek.harness.business.pojo.entity.ChatMessage;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * 上下文压缩语义测试：压缩点（role=summary）之后的消息才是模型上下文，
 * 更早的原文保留在记录里但不再进入模型请求（只由摘要代表）。
 */
class ContextCompressionTest {

    /** buildTranscript 只用 ObjectMapper 解析工具卡 JSON，其它协作者传 null 即可。 */
    private final ContextCompressService service =
            new ContextCompressService(null, null, null, null, null, new ObjectMapper());

    private static ChatMessage message(Long id, String role, String content) {
        ChatMessage message = new ChatMessage();
        message.setId(id);
        message.setRole(role);
        message.setContent(content);
        return message;
    }

    private static List<ChatMessage> compressedHistory() {
        List<ChatMessage> list = new ArrayList<>();
        list.add(message(1L, "user", "帮我优化构建速度"));
        list.add(message(2L, "assistant", "已修改 vite.config.js"));
        list.add(message(3L, "summary", "此前已优化构建（vite.config.js）"));
        list.add(message(4L, "user", "再帮我看下测试速度"));
        return list;
    }

    @Test
    void 未压缩时上下文从第一条开始() {
        List<ChatMessage> list = List.of(message(1L, "user", "a"), message(2L, "assistant", "b"));
        assertEquals(-1, MessageService.lastSummaryIndex(list));
        assertEquals(0, MessageService.contextStartIndex(list));
    }

    @Test
    void 压缩点即最近一条摘要消息本身() {
        List<ChatMessage> list = compressedHistory();
        assertEquals(2, MessageService.lastSummaryIndex(list));
        assertEquals(2, MessageService.contextStartIndex(list));
    }

    @Test
    void 多次压缩以最后一次为起点() {
        List<ChatMessage> list = compressedHistory();
        list.add(message(5L, "summary", "第二次压缩的摘要"));
        assertEquals(4, MessageService.lastSummaryIndex(list));
        assertEquals(4, MessageService.contextStartIndex(list));
    }

    @Test
    void 摘要输入保留正文与工具脉络但不含工具输出() {
        ChatMessage processRow = message(2L, "assistant", "我先看一下目录结构");
        processRow.setToolCalls("[{\"id\":\"c1\",\"type\":\"function\"}]");
        processRow.setTools("[{\"title\":\"列出目录 src\"},{\"title\":\"读取 package.json\"}]");

        String transcript = service.buildTranscript(List.of(message(1L, "user", "帮我看看项目"), processRow));

        assertTrue(transcript.contains("### 用户"));
        assertTrue(transcript.contains("帮我看看项目"));
        assertTrue(transcript.contains("### 助手"));
        assertTrue(transcript.contains("我先看一下目录结构"));
        assertTrue(transcript.contains("（助手调用工具：列出目录 src；读取 package.json）"));
    }

    @Test
    void 已压缩过的摘要作为整体进入新的摘要输入() {
        String transcript = service.buildTranscript(List.of(message(3L, "summary", "此前已完成 A、B")));
        assertTrue(transcript.contains("【此前的压缩摘要】"));
        assertTrue(transcript.contains("此前已完成 A、B"));
        assertFalse(transcript.contains("###"));
    }

    @Test
    void 空白内容的消息不进入摘要输入() {
        String transcript = service.buildTranscript(List.of(message(1L, "user", "   "), message(2L, "assistant", "")));
        assertEquals("", transcript);
    }
}
