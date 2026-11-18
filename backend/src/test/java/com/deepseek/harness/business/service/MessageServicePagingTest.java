package com.deepseek.harness.business.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.conditions.Wrapper;
import com.baomidou.mybatisplus.core.metadata.TableInfoHelper;
import com.deepseek.harness.business.dao.MessageColumnLimits;
import com.deepseek.harness.business.dao.MessageMapper;
import com.deepseek.harness.business.pojo.entity.ChatMessage;
import com.deepseek.harness.business.pojo.vo.MessageVO;
import com.deepseek.harness.business.pojo.vo.PageVO;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.apache.ibatis.builder.MapperBuilderAssistant;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * 会话消息分页的游标行为。
 *
 * <p>为什么值得单测：分页是本项目最容易「看起来能用、其实是死按钮」的地方。
 * 前端「加载更早」一旦拿到 {@code nextBefore = null} 就再也点不动，
 * 而这类问题在手工点击时很难发现（要恰好翻到某一页全是过程行才会暴露）。
 */
class MessageServicePagingTest {

    private MessageMapper messageMapper;
    private MessageService service;

    @BeforeEach
    void setUp() {
        // LambdaQueryWrapper 拼列名要用 TableInfo 缓存，单测没有 MyBatis 容器，手动初始化一次
        if (TableInfoHelper.getTableInfo(ChatMessage.class) == null) {
            TableInfoHelper.initTableInfo(
                    new MapperBuilderAssistant(new MybatisConfiguration(), ""), ChatMessage.class);
        }
        messageMapper = mock(MessageMapper.class);
        MessageColumnLimits columnLimits = mock(MessageColumnLimits.class);
        service = new MessageService(
                messageMapper,
                new ObjectMapper(),
                mock(ProviderService.class),
                columnLimits,
                mock(SessionService.class),
                mock(RemoteServerService.class));
    }

    /** 构造一条 user 消息（user 行永远可展示）。 */
    private ChatMessage userRow(long id) {
        ChatMessage m = new ChatMessage();
        m.setId(id);
        m.setSessionId(1L);
        m.setRole("user");
        m.setContent("问题 " + id);
        m.setCreatedAt(LocalDateTime.now());
        return m;
    }

    /**
     * 构造一条「纯过程行」：assistant + 有 tool_calls + 无正文/无工具卡 → 不可展示。
     *
     * <p>这正是真实对话里占多数、也是最容易被误当成「加载不出来」的那类行。
     */
    private ChatMessage processRow(long id) {
        ChatMessage m = new ChatMessage();
        m.setId(id);
        m.setSessionId(1L);
        m.setRole("assistant");
        m.setContent("");
        m.setToolCalls("[{\"id\":\"c1\",\"function\":{\"name\":\"read_file\",\"arguments\":\"{}\"}}]");
        m.setTools(null);
        m.setReasoning(null);
        m.setCreatedAt(LocalDateTime.now());
        return m;
    }

    @Test
    void 首页返回最近一页且升序() {
        // 倒序取回（模拟 orderByDesc + LIMIT 的结果顺序）
        List<ChatMessage> rows = List.of(userRow(5), userRow(4), userRow(3));
        when(messageMapper.selectList(any(Wrapper.class))).thenReturn(new ArrayList<>(rows));

        PageVO<MessageVO> page = service.pageBySession(1L, null, 3);

        assertEquals(3, page.getItems().size());
        // 对外必须是升序：id 3, 4, 5
        assertEquals(3L, page.getItems().get(0).getId());
        assertEquals(5L, page.getItems().get(2).getId());
        // 游标指向本页最早一条，供下一次往前翻
        assertEquals(3L, page.getNextBefore());
        assertFalse(page.isHasMore());
    }

    @Test
    void 还有更早的消息时标记为有更多() {
        // want=2、fetch=6；这里给满 6 行，说明后面可能还有
        List<ChatMessage> rows = new ArrayList<>();
        for (long id = 6; id >= 1; id--) {
            rows.add(userRow(id));
        }
        when(messageMapper.selectList(any(Wrapper.class))).thenReturn(rows);

        PageVO<MessageVO> page = service.pageBySession(1L, null, 2);

        assertEquals(2, page.getItems().size());
        assertTrue(page.isHasMore());
        assertNotNull(page.getNextBefore());
    }

    /**
     * 整页都是过程行时，游标仍必须前进。
     *
     * <p>这是本次修复的核心回归点：若游标取「本页最后一条展示消息」，整页无展示消息时
     * 就会得到 null，前端「加载更早」从此变成死按钮——用户看到的就是「点了没反应」。
     */
    @Test
    void 整页都是过程行时游标仍然前进() {
        List<ChatMessage> rows = new ArrayList<>();
        for (long id = 9; id >= 5; id--) {
            rows.add(processRow(id));
        }
        when(messageMapper.selectList(any(Wrapper.class))).thenReturn(rows);

        PageVO<MessageVO> page = service.pageBySession(1L, null, 2);

        assertTrue(page.getItems().isEmpty(), "整页都是过程行时没有可展示内容");
        assertEquals(5L, page.getNextBefore(), "游标必须退回到本批最早一条，否则再也翻不动");
    }

    @Test
    void 没有任何数据时游标为null且不再有更多() {
        when(messageMapper.selectList(any(Wrapper.class))).thenReturn(new ArrayList<>());

        PageVO<MessageVO> page = service.pageBySession(1L, 100L, 2);

        assertTrue(page.getItems().isEmpty());
        assertNull(page.getNextBefore());
        assertFalse(page.isHasMore());
    }

    /**
     * 提问导航必须覆盖全部提问，且序号按时间顺序连续。
     *
     * <p>这是「右侧导航没展示全部提问」的回归点：导航数据必须来自全量查询，
     * 不能受正文分页影响；序号也必须连续，否则悬浮卡里的 #N 与实际第几问对不上。
     */
    @Test
    void 提问锚点覆盖全部提问且序号连续() {
        List<ChatMessage> rows = new ArrayList<>();
        rows.add(userRow(1));
        // 助手回答不该进导航
        ChatMessage assistant = new ChatMessage();
        assistant.setId(2L);
        assistant.setSessionId(1L);
        assistant.setRole("assistant");
        assistant.setContent("回答");
        rows.add(assistant);
        rows.add(userRow(3));
        // 空内容的 user 行（如仅附件的占位）跳过，不占序号
        ChatMessage empty = userRow(4);
        empty.setContent("   ");
        rows.add(empty);
        rows.add(userRow(5));
        when(messageMapper.selectList(any(Wrapper.class))).thenReturn(rows);

        List<Map<String, Object>> anchors = service.questionAnchors(1L);

        assertEquals(3, anchors.size(), "三条有内容的提问都应出现");
        assertEquals(1, anchors.get(0).get("index"));
        assertEquals(3L, anchors.get(1).get("id"));
        assertEquals(3, anchors.get(2).get("index"), "序号必须连续：跳过空提问后仍是 1,2,3");
        assertEquals(5L, anchors.get(2).get("id"));
    }
}
