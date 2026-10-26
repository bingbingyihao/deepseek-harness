package com.deepseek.harness.common;

import java.sql.SQLException;
import java.util.List;
import lombok.extern.slf4j.Slf4j;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.dao.RecoverableDataAccessException;
import org.springframework.dao.TransientDataAccessException;

/**
 * 数据库瞬时故障的重试辅助。
 *
 * <p>落库失败分两类，处置方式完全不同：
 * <ul>
 *   <li><b>瞬时故障</b>（死锁、锁等待超时、连接被重置/服务端断开、连接池枯竭）：稍等重试即成功，
 *       直接放弃会让一次好好的对话平白中断；</li>
 *   <li><b>确定性故障</b>（字段超长、约束冲突、SQL 语法错误）：重试一万次也一样失败，
 *       必须靠截断/降级或修正数据解决——盲目重试只会拖长失败时间。</li>
 * </ul>
 * 因此先判别再重试：只对瞬时故障退避重试，其余立即上抛由调用方降级。
 */
@Slf4j
public final class DbRetry {

    /** MySQL 中值得重试的错误码：锁等待超时、死锁、连接数满、服务端关闭、连接中断。 */
    private static final List<Integer> RETRYABLE_ERROR_CODES = List.of(
            1040, // ER_CON_COUNT_ERROR：连接数已满
            1053, // ER_SERVER_SHUTDOWN：服务端正在关闭
            1158, // ER_NET_READ_INTERRUPTED
            1159, // ER_NET_WRITE_INTERRUPTED
            1160, // ER_NET_ERROR_ON_WRITE
            1161, // ER_NET_READ_ERROR
            1205, // ER_LOCK_WAIT_TIMEOUT
            1213, // ER_LOCK_DEADLOCK
            2002, // CR_CONNECTION_ERROR
            2003, // CR_CONN_HOST_ERROR
            2006, // CR_SERVER_GONE_ERROR
            2013); // CR_SERVER_LOST

    /** 网络/服务端失效类提示（部分驱动只给消息不给错误码时的兜底判定）。 */
    private static final List<String> RETRYABLE_HINTS = List.of(
            "deadlock",
            "lock wait timeout",
            "connection reset",
            "connection is closed",
            "communications link failure",
            "no operations allowed after connection closed");

    private DbRetry() {}

    /**
     * 执行带重试的操作。
     *
     * @param action   实际操作
     * @param attempts 总尝试次数（&ge; 1）
     * @param baseDelayMillis 首次重试前的等待毫秒数，之后按倍数递增（退避）
     * @param what     操作描述，仅用于日志
     * @return action 的返回值
     * @throws RuntimeException 非瞬时故障立即上抛；瞬时故障用尽重试次数后上抛最后一次异常
     */
    public static <T> T run(java.util.function.Supplier<T> action, int attempts, long baseDelayMillis, String what) {
        int maxAttempts = Math.max(attempts, 1);
        RuntimeException last = null;
        for (int attempt = 1; attempt <= maxAttempts; attempt++) {
            try {
                return action.get();
            } catch (RuntimeException e) {
                last = e;
                if (attempt >= maxAttempts || !isTransient(e)) {
                    throw e;
                }
                long delay = baseDelayMillis * (1L << (attempt - 1)); // 指数退避：base, 2×base, 4×base…
                log.warn("{}失败（第 {}/{} 次，判定为瞬时故障，{}ms 后重试）: {}", what, attempt, maxAttempts, delay, e.getMessage());
                sleep(delay);
            }
        }
        throw last; // 理论不可达（attempts ≥ 1 时循环内必返回或抛出）
    }

    /**
     * 判断异常是否为值得重试的瞬时故障。
     *
     * <p>判定顺序：确定性冲突（如字段超长）优先排除，再按 Spring 的异常体系与 MySQL 错误码判定，
     * 最后才用消息关键字兜底。
     */
    public static boolean isTransient(Throwable error) {
        for (Throwable t = error; t != null; t = t.getCause() == t ? null : t.getCause()) {
            // 数据完整性冲突（含 Data too long / 唯一键冲突）是确定性问题，重试无意义
            if (t instanceof DataIntegrityViolationException) {
                return false;
            }
            if (t instanceof TransientDataAccessException || t instanceof RecoverableDataAccessException) {
                return true;
            }
            if (t instanceof SQLException sql && isTransientSql(sql)) {
                return true;
            }
            String message = t.getMessage();
            if (message != null) {
                String lower = message.toLowerCase(java.util.Locale.ROOT);
                for (String hint : RETRYABLE_HINTS) {
                    if (lower.contains(hint)) {
                        return true;
                    }
                }
            }
        }
        return false;
    }

    private static boolean isTransientSql(SQLException sql) {
        if (sql.getSQLState() != null && sql.getSQLState().startsWith("08")) {
            return true; // 08xxx：连接异常类
        }
        return RETRYABLE_ERROR_CODES.contains(sql.getErrorCode());
    }

    private static void sleep(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("重试等待被中断", e);
        }
    }
}
