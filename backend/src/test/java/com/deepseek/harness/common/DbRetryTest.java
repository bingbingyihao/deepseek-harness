package com.deepseek.harness.common;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.sql.SQLException;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.dao.QueryTimeoutException;

/**
 * 数据库重试判定测试。
 *
 * <p>关键在于「分清能不能重试」：瞬时故障（死锁/连接重置）重试即可救回一次对话；
 * 而字段超长这类确定性故障重试一万次也一样失败，只会白白拖长用户的等待。
 * 判错方向比不重试更糟 —— 把超长当瞬时故障重试，会让每一次大文件写入都卡住数秒。
 */
class DbRetryTest {

    @Test
    void 瞬时故障会重试并最终成功() {
        AtomicInteger calls = new AtomicInteger();
        String result = DbRetry.run(
                () -> {
                    if (calls.incrementAndGet() < 3) {
                        throw new QueryTimeoutException("connection reset");
                    }
                    return "ok";
                },
                3,
                1L,
                "测试落库");

        assertEquals("ok", result);
        assertEquals(3, calls.get(), "应在第 3 次尝试成功");
    }

    @Test
    void 瞬时故障用尽次数后上抛() {
        AtomicInteger calls = new AtomicInteger();
        assertThrows(
                QueryTimeoutException.class,
                () -> DbRetry.run(
                        () -> {
                            calls.incrementAndGet();
                            throw new QueryTimeoutException("deadlock");
                        },
                        3,
                        1L,
                        "测试落库"));
        assertEquals(3, calls.get(), "重试次数应为 3");
    }

    /**
     * 字段超长属确定性故障：必须立即上抛由调用方降级，不能浪费三次重试。
     * 这是本类最重要的一条约束。
     */
    @Test
    void 字段超长不重试() {
        AtomicInteger calls = new AtomicInteger();
        assertThrows(
                DataIntegrityViolationException.class,
                () -> DbRetry.run(
                        () -> {
                            calls.incrementAndGet();
                            throw new DataIntegrityViolationException("Data too long for column 'tool_calls'");
                        },
                        3,
                        1L,
                        "测试落库"));
        assertEquals(1, calls.get(), "确定性故障只应尝试一次");
    }

    @Test
    void 识别mysql瞬时错误码() {
        assertTrue(DbRetry.isTransient(new SQLException("Lock wait timeout exceeded", "HY000", 1205)));
        assertTrue(DbRetry.isTransient(new SQLException("Deadlock found", "40001", 1213)));
        assertTrue(DbRetry.isTransient(new SQLException("Server gone", "08S01", 2006)));
        assertTrue(DbRetry.isTransient(new SQLException("连接异常", "08003", 0)));
    }

    @Test
    void 普通sql错误不算瞬时() {
        assertFalse(DbRetry.isTransient(new SQLException("Syntax error", "42000", 1064)));
        assertFalse(DbRetry.isTransient(new IllegalArgumentException("参数不合法")));
    }

    /** 异常链里的根因也要被识别：驱动常把 SQLException 包在 Spring 异常里。 */
    @Test
    void 按异常链判定根因() {
        RuntimeException wrapped = new RuntimeException("落库失败", new SQLException("Deadlock found", "40001", 1213));
        assertTrue(DbRetry.isTransient(wrapped));
    }

    @Test
    void attempts小于一时也至少尝试一次() {
        AtomicInteger calls = new AtomicInteger();
        assertEquals(
                "ok",
                DbRetry.run(
                        () -> {
                            calls.incrementAndGet();
                            return "ok";
                        },
                        0,
                        1L,
                        "测试落库"));
        assertEquals(1, calls.get());
    }
}
