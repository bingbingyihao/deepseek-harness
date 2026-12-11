package com.deepseek.harness.business.dao;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.deepseek.harness.common.Utf8;
import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.ResultSet;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.ConnectionCallback;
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
     * 探测路径（生产环境实际入口）：从 JDBC 元数据读到的列类型换算成字节上限。
     *
     * <p>这条用例同时守住一个并发陷阱：探测过程会批量写内部缓存，若 {@code limitBytes}
     * 用 {@code computeIfAbsent} 实现，会因「在 mapping function 内修改同一个 map」而抛异常。
     * 因此必须走真实触发路径，不能只测 {@code fixed()}。
     *
     * <p>换成元数据之后，「元数据只读一次（结果被缓存）」这条承诺依然要守住，
     * 因此仍然校验 callback 只被调用一次。
     */
    @Test
    void 按元数据结果换算列上限() throws Exception {
        ResultSet rs = resultSet(List.of(
                // 历史库：这三列还是 TEXT（64KB）
                column("tool_calls", "TEXT", 65_535),
                column("stats", "TEXT", 65_535),
                column("deliverables", "TEXT", 65_535),
                // 已迁移：MEDIUMTEXT
                column("content", "MEDIUMTEXT", 16_777_215),
                column("reasoning", "MEDIUMTEXT", 16_777_215),
                column("tools", "MEDIUMTEXT", 16_777_215)));
        JdbcTemplate jdbc = jdbcWithColumns(rs);

        MessageColumnLimits limits = MessageColumnLimits.probing(jdbc);

        assertTrue(limits.limitBytes(MessageColumnLimits.TOOL_CALLS) < 65_535, "TEXT 列应取 64KB 量级上限");
        assertEquals(
                limits.limitBytes(MessageColumnLimits.CONTENT),
                limits.limitBytes(MessageColumnLimits.TOOLS),
                "同为 MEDIUMTEXT 的列上限应一致");
        assertTrue(
                limits.limitBytes(MessageColumnLimits.CONTENT) > limits.limitBytes(MessageColumnLimits.TOOL_CALLS),
                "MEDIUMTEXT 上限必须大于 TEXT");
        // 元数据只读一次（缓存生效）
        verify(jdbc, times(1)).execute(any(ConnectionCallback.class));
    }

    /**
     * H2 的 CLOB 按 mediumtext 同等对待。
     *
     * <p>这条用例是「H2 兜底模式」的关键：H2 报的 {@code TYPE_NAME} 是 {@code CLOB}
     * （或 {@code CHARACTER VARYING}），若不认这两个名字，长文本列会全部落到
     * 「未知类型 → 保守 64KB」，工具结果被无谓多截断。
     */
    @Test
    void H2的CLOB与变长字符列都能被识别() throws Exception {
        ResultSet rs = resultSet(List.of(
                column("content", "CLOB", 0),
                column("reasoning", "CHARACTER LARGE OBJECT", 0),
                column("model", "CHARACTER VARYING", 64)));
        JdbcTemplate jdbc = jdbcWithColumns(rs);

        MessageColumnLimits limits = MessageColumnLimits.probing(jdbc);

        assertTrue(
                limits.limitBytes(MessageColumnLimits.CONTENT) > 65_535,
                "H2 的 CLOB 不应被当成 TEXT 量级，实际：" + limits.limitBytes(MessageColumnLimits.CONTENT));
        // 变长字符列按字符数 × 4 换算，再被 MIN_FIELD_BYTES 抬到 1KB 下限
        assertEquals(1_024, limits.limitBytes("model"), "应被抬到最小可用下限");
    }

    /** 元数据不可读（权限/连接未就绪）时按保守值继续，绝不影响落库主流程。 */
    @Test
    void 探测失败时降级为保守上限且不抛异常() {
        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        when(jdbc.execute(any(ConnectionCallback.class))).thenThrow(new RuntimeException("连接不可用"));

        MessageColumnLimits limits = MessageColumnLimits.probing(jdbc);
        int limit = limits.limitBytes(MessageColumnLimits.TOOL_CALLS);
        assertTrue(limit > 0 && limit <= 65_535, "应回落到 TEXT 量级的保守上限");
        // 仍可正常截断，不会因探测失败而把异常抛给落库调用方
        assertTrue(
                limits.fit(MessageColumnLimits.TOOL_CALLS, "啊".repeat(50_000)).length() < 50_000);
    }

    /**
     * 元数据里一行都没有（表还没建）时保持「未探测」，下次还会再试。
     *
     * <p>这一条对应真实时序：后端可能在建表脚本执行完之前就被调用。
     * 若此时把 probed 置位，整个进程生命周期都会用保守上限。
     */
    @Test
    void 元数据为空时不置位探测标记() throws Exception {
        JdbcTemplate jdbc = jdbcWithColumns(resultSet(List.of()));

        MessageColumnLimits limits = MessageColumnLimits.probing(jdbc);
        assertTrue(limits.limitBytes(MessageColumnLimits.TOOL_CALLS) > 0);
        // 两次取值应各触发一次探测：说明「空结果」没有被当成「探测完成」
        limits.limitBytes(MessageColumnLimits.CONTENT);
        verify(jdbc, times(2)).execute(any(ConnectionCallback.class));
    }

    // ---------------- 构造元数据替身 ----------------

    /** 一行「列名 + 类型名 + 字符容量」。 */
    private static Map<String, Object> column(String name, String typeName, long size) {
        return Map.of("COLUMN_NAME", name, "TYPE_NAME", typeName, "COLUMN_SIZE", size);
    }

    /** 用给定行造一个只实现 getString/getLong 的 ResultSet 替身。 */
    private static ResultSet resultSet(List<Map<String, Object>> rows) throws Exception {
        ResultSet rs = mock(ResultSet.class);
        final int[] cursor = {-1}; // 第一次 next() 前进到第 0 行
        when(rs.next()).thenAnswer(inv -> ++cursor[0] < rows.size());
        when(rs.getString(anyString())).thenAnswer(inv -> {
            Map<String, Object> row = rows.get(cursor[0]);
            Object value = row.get(inv.<String>getArgument(0));
            return value == null ? null : String.valueOf(value);
        });
        when(rs.getLong(anyString())).thenAnswer(inv -> {
            Map<String, Object> row = rows.get(cursor[0]);
            Object value = row.get(inv.<String>getArgument(0));
            return value == null ? 0L : ((Number) value).longValue();
        });
        when(rs.getMetaData()).thenReturn(null);
        return rs;
    }

    /** 造一个 JdbcTemplate 替身：执行任何 ConnectionCallback 都返回给定 ResultSet 的内容。 */
    private JdbcTemplate jdbcWithColumns(ResultSet rs) throws Exception {
        DatabaseMetaData meta = mock(DatabaseMetaData.class);
        when(meta.getColumns(any(), any(), anyString(), any())).thenReturn(rs);
        Connection connection = mock(Connection.class);
        when(connection.getMetaData()).thenReturn(meta);
        when(connection.getCatalog()).thenReturn("testdb");

        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        // execute(ConnectionCallback) 是泛型方法，Mockito 的 answer 需原样调用 callback
        when(jdbc.execute(any(ConnectionCallback.class))).thenAnswer(inv -> {
            ConnectionCallback<?> callback = inv.getArgument(0);
            return callback.doInConnection(connection);
        });
        return jdbc;
    }
}
