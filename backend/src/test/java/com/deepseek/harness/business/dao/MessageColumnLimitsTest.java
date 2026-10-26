package com.deepseek.harness.business.dao;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.deepseek.harness.common.Utf8;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;

/**
 * 列容量兜底测试。
 *
 * <p>这里的核心承诺是「落库前就把内容压进列容量内」：只要这一步生效，
 * 超长内容就不会触发 Data too long，也就不会打断工具调用循环。
 */
class MessageColumnLimitsTest {

    /** 模拟「历史库仍是 TEXT」的情形：tool_calls 只有 64KB。 */
    private MessageColumnLimits textColumns() {
        return MessageColumnLimits.fixed(Map.of(
                MessageColumnLimits.TOOL_CALLS, 60_000,
                MessageColumnLimits.TOOLS, 60_000));
    }

    @Test
    void 未超限时原样返回() {
        MessageColumnLimits limits = textColumns();
        assertEquals("短内容", limits.fit(MessageColumnLimits.TOOL_CALLS, "短内容"));
        assertNull(limits.fit(MessageColumnLimits.TOOL_CALLS, null));
        assertFalse(limits.overflows(MessageColumnLimits.TOOL_CALLS, "短内容"));
    }

    @Test
    void 超限时截断到列容量内() {
        MessageColumnLimits limits = textColumns();
        String huge = "啊".repeat(50_000); // 汉字 3 字节 → 15 万字节，远超 6 万上限

        assertTrue(limits.overflows(MessageColumnLimits.TOOL_CALLS, huge));
        String fitted = limits.fit(MessageColumnLimits.TOOL_CALLS, huge);
        assertTrue(Utf8.byteLength(fitted) <= limits.limitBytes(MessageColumnLimits.TOOL_CALLS), "截断后必须不超过列容量");
        // 截断按字符边界，不能切出乱码
        assertTrue(huge.startsWith(fitted));
    }

    /** 中文字符串的字节数是字符数的 3 倍，按字符判断会漏判——这里确认按字节生效。 */
    @Test
    void 按字节而非字符判定超限() {
        MessageColumnLimits limits = MessageColumnLimits.fixed(Map.of(MessageColumnLimits.STATS, 30_000));
        String text = "中".repeat(11_000); // 11k 字符、33k 字节

        assertTrue(limits.overflows(MessageColumnLimits.STATS, text), "33k 字节应超 30k 上限");
        assertEquals(11_000, text.length(), "字符数本身看着并未超限");
    }

    @Test
    void 未配置的列按保守上限处理() {
        MessageColumnLimits limits = MessageColumnLimits.fixed(Map.of());
        // 无覆盖时回落到 TEXT 量级，不会误判成无限大
        assertTrue(limits.limitBytes("未知列") > 0);
        assertTrue(limits.limitBytes("未知列") <= 65_535);
    }

    /**
     * 探测路径（生产环境实际入口）：从 information_schema 读到的列类型换算成字节上限。
     *
     * <p>这条用例同时守住一个并发陷阱：探测过程会批量写内部缓存，若 {@code limitBytes}
     * 用 {@code computeIfAbsent} 实现，会因「在 mapping function 内修改同一个 map」而抛异常。
     * 因此必须走真实触发路径，不能只测 {@code fixed()}。
     */
    @Test
    void 按information_schema结果换算列上限() {
        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        when(jdbc.queryForList(anyString()))
                .thenReturn(List.of(
                        // 历史库：这三列还是 TEXT（64KB）
                        row("tool_calls", "text"),
                        row("stats", "text"),
                        row("deliverables", "text"),
                        // 已迁移：MEDIUMTEXT
                        row("content", "mediumtext"),
                        row("reasoning", "mediumtext"),
                        row("tools", "mediumtext")));

        MessageColumnLimits limits = MessageColumnLimits.probing(jdbc);

        assertTrue(limits.limitBytes(MessageColumnLimits.TOOL_CALLS) < 65_535, "TEXT 列应取 64KB 量级上限");
        assertEquals(
                limits.limitBytes(MessageColumnLimits.CONTENT),
                limits.limitBytes(MessageColumnLimits.TOOLS),
                "同为 MEDIUMTEXT 的列上限应一致");
        assertTrue(
                limits.limitBytes(MessageColumnLimits.CONTENT) > limits.limitBytes(MessageColumnLimits.TOOL_CALLS),
                "MEDIUMTEXT 上限必须大于 TEXT");
        // 元数据只查一次（缓存生效）
        verify(jdbc, times(1)).queryForList(anyString());
    }

    /**
     * 带长度类型按 character_octet_length 换算。
     *
     * <p>注意：结果会被 {@code MIN_FIELD_BYTES} 抬到 1KB 下限 —— 该下限是为了避免
     * 「容量探测异常小 → 把所有内容都截成碎片」。短列（如 tool_call_id varchar(64)）
     * 本身不参与截断（只有长文本列会走 {@code fit}），因此抬高不影响正确性。
     */
    @Test
    void 带长度类型按octetLength换算且不低于下限() {
        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        Map<String, Object> row = new HashMap<>();
        row.put("COLUMN_NAME", "tool_call_id");
        row.put("DATA_TYPE", "varchar");
        row.put("CHARACTER_OCTET_LENGTH", 64L);
        when(jdbc.queryForList(anyString())).thenReturn(List.of(row));

        MessageColumnLimits limits = MessageColumnLimits.probing(jdbc);
        assertEquals(1_024, limits.limitBytes("tool_call_id"), "应被抬到最小可用下限");
    }

    /** 元数据不可读（权限/连接未就绪）时按保守值继续，绝不影响落库主流程。 */
    @Test
    void 探测失败时降级为保守上限且不抛异常() {
        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        when(jdbc.queryForList(anyString())).thenThrow(new RuntimeException("连接不可用"));

        MessageColumnLimits limits = MessageColumnLimits.probing(jdbc);
        int limit = limits.limitBytes(MessageColumnLimits.TOOL_CALLS);
        assertTrue(limit > 0 && limit <= 65_535, "应回落到 TEXT 量级的保守上限");
        // 仍可正常截断，不会因探测失败而把异常抛给落库调用方
        assertTrue(
                limits.fit(MessageColumnLimits.TOOL_CALLS, "啊".repeat(50_000)).length() < 50_000);
    }

    private static Map<String, Object> row(String column, String dataType) {
        Map<String, Object> row = new HashMap<>();
        row.put("COLUMN_NAME", column);
        row.put("DATA_TYPE", dataType);
        return row;
    }
}
