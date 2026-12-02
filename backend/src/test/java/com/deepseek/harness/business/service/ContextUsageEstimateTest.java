package com.deepseek.harness.business.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.conditions.Wrapper;
import com.baomidou.mybatisplus.core.metadata.TableInfoHelper;
import com.deepseek.harness.business.dao.MessageColumnLimits;
import com.deepseek.harness.business.dao.MessageMapper;
import com.deepseek.harness.business.pojo.entity.ChatMessage;
import com.deepseek.harness.business.pojo.vo.ContextVO;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import org.apache.ibatis.builder.MapperBuilderAssistant;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * 上下文占用估算的口径。
 *
 * <p>为什么值得单测：占用条是用户判断「还能不能聊」的唯一依据，而落库字段里有相当一部分
 * <b>模型根本收不到</b>（思考过程、工具卡片）。这两项一旦被算进去，占比会系统性虚高——
 * 典型表现就是「显示 100% 了但对话还能正常继续」，用户会以为进度条坏了。
 *
 * <p>本测试把口径钉死为「只算真正发给模型的内容」，与 {@code buildLlmMessages} 对齐。
 */
class ContextUsageEstimateTest {

    private MessageMapper messageMapper;
    private ProviderService providerService;
    private MessageService service;

    @BeforeEach
    void setUp() {
        if (TableInfoHelper.getTableInfo(ChatMessage.class) == null) {
            TableInfoHelper.initTableInfo(
                    new MapperBuilderAssistant(new MybatisConfiguration(), ""), ChatMessage.class);
        }
        messageMapper = mock(MessageMapper.class);
        providerService = mock(ProviderService.class);
        // 固定 1000k 窗口：断言里要按这个基数换算，避免被默认值变化影响
        when(providerService.activeWindowTokens()).thenReturn(1_000_000L);
        service = new MessageService(
                messageMapper,
                new ObjectMapper(),
                providerService,
                mock(MessageColumnLimits.class),
                mock(SessionService.class),
                mock(RemoteServerService.class));
    }

    private ChatMessage row(long id, String role, String content) {
        ChatMessage m = new ChatMessage();
        m.setId(id);
        m.setSessionId(1L);
        m.setRole(role);
        m.setContent(content);
        m.setCreatedAt(LocalDateTime.now());
        return m;
    }

    private void givenMessages(ChatMessage... rows) {
        when(messageMapper.selectLastSummaryId(anyLong())).thenReturn(null);
        when(messageMapper.selectList(any(Wrapper.class))).thenReturn(new ArrayList<>(List.of(rows)));
    }

    /** 同样内容的思考过程，计不计算入占用应完全不影响结果。 */
    @Test
    void 思考过程不计入上下文占用() {
        ChatMessage withReasoning = row(1L, "assistant", "答案");
        withReasoning.setReasoning("这是一段很长的思考过程".repeat(500));

        ChatMessage withoutReasoning = row(1L, "assistant", "答案");
        withoutReasoning.setReasoning(null);

        givenMessages(withReasoning);
        double withK = service.getContext(1L).getUsed();

        givenMessages(withoutReasoning);
        double withoutK = service.getContext(1L).getUsed();

        assertEquals(withoutK, withK, 0.001, "reasoning 不发给模型，不应计入上下文占用");
    }

    /**
     * 工具卡片（tools）不计入，且工具输出不会被重复计算。
     *
     * <p>这是虚高的主因：卡片里的 detail 与 role=tool 行的 content 是同一份工具输出，
     * 两边都算等于每次工具结果计两遍。
     */
    @Test
    void 工具卡片不计入且工具输出不被重复计算() {
        String toolOutput = "命令输出".repeat(2000);

        ChatMessage assistant = row(1L, "assistant", "");
        assistant.setToolCalls("[{\"id\":\"c1\",\"type\":\"function\"}]");
        ChatMessage tool = row(2L, "tool", toolOutput);

        // 场景 A：只有 tool 行（卡片为空）
        givenMessages(assistant, tool);
        double withoutCardsK = service.getContext(1L).getUsed();

        // 场景 B：同样的 tool 行，但 assistant 上挂了内容完全相同的工具卡片
        ChatMessage assistantWithCards = row(1L, "assistant", "");
        assistantWithCards.setToolCalls("[{\"id\":\"c1\",\"type\":\"function\"}]");
        assistantWithCards.setTools("[{\"id\":\"c1\",\"detail\":\"" + toolOutput + "\"}]");
        givenMessages(assistantWithCards, tool);
        double withCardsK = service.getContext(1L).getUsed();

        assertEquals(withoutCardsK, withCardsK, 0.001, "工具卡片仅展示用，不应计入；否则工具输出被计两遍");
    }

    /** 压缩摘要行会作为 system 消息发给模型，必须计入（此前被漏算）。 */
    @Test
    void 压缩摘要行计入占用() {
        ChatMessage summary = row(5L, MessageService.ROLE_SUMMARY, "摘要内容".repeat(300));

        givenMessages();
        double emptyK = service.getContext(1L).getUsed();

        givenMessages(summary);
        double withSummaryK = service.getContext(1L).getUsed();

        assertTrue(withSummaryK > emptyK, "压缩摘要作为 system 消息发送给模型，必须计入；此前按 id>summaryId 查询把它漏掉了");
    }

    /** 实时增量只应是正文：传入的 extraChars 要如实计入。 */
    @Test
    void 未落库的正文增量计入占用() {
        givenMessages();
        double base = service.getContext(1L).getUsed();
        double withExtra = service.getContext(1L, 20_000L).getUsed();

        // 20000 字符 ÷ 2 ÷ 1000 = 10k
        assertEquals(base + 10.0, withExtra, 0.1);
    }

    /** 空会话也应有基础占用：常驻 system 提示每轮都发。 */
    @Test
    void 空会话包含常驻系统提示的基础占用() {
        givenMessages();
        ContextVO context = service.getContext(1L);

        assertTrue(context.getUsed() > 0, "系统提示每轮都发给模型，空会话也不该是 0 占用");
        assertEquals(1000.0, context.getTotal(), 0.001, "总量应取当前模型窗口");
    }
}
