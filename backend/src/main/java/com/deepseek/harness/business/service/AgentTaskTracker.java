package com.deepseek.harness.business.service;

import java.time.Instant;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

/**
 * 「转出 Agent」这类耗时任务的进度跟踪。
 *
 * <h2>为什么要改成异步任务</h2>
 *
 * <p>转出 Agent 要跑三步：复制会话产物、让模型生成 README、让模型挑工具。
 * 两次模型调用各自可能十几秒，最坏情况接近两分钟。同步 HTTP 请求撑不住：
 *
 * <ul>
 *   <li>Nginx 默认 {@code proxy_read_timeout} 60 秒 → 前端收到 504，</li>
 *   <li>而服务端其实<b>还在跑</b>，用户重试就会造出第二个 Agent。</li>
 * </ul>
 *
 * <p>改成「提交任务 → 立刻返回任务 id → 前端轮询进度」之后，每个请求都是毫秒级，
 * 中间层怎么配超时都不会误伤。
 *
 * <h2>进度为什么不落库</h2>
 *
 * <p>这是分钟级的短任务，进程重启后前端最多再点一次（代价很低）。
 * 为它建一张任务表 + 迁移脚本，维护成本远大于收益。
 * 但也因此<b>必须</b>设过期时间：否则 map 会随进程运行时间无限增长。
 */
@Slf4j
@Component
public class AgentTaskTracker {

    /** 任务保留时长：足够前端轮询取到结果，又不会让 map 无限增长。 */
    private static final long KEEP_MILLIS = 10 * 60 * 1000L;

    /** 单个用户同时允许几个转出任务（防止连点造出一堆 Agent）。 */
    private static final int MAX_RUNNING_PER_USER = 2;

    /** 执行线程：这类任务是 IO/网络等待型，不需要很多线程。 */
    private final ExecutorService executor = Executors.newFixedThreadPool(4, r -> {
        Thread t = new Thread(r, "agent-create-task");
        t.setDaemon(true);
        return t;
    });

    private final Map<String, Task> tasks = new ConcurrentHashMap<>();

    private final Map<Long, AtomicInteger> runningPerUser = new ConcurrentHashMap<>();

    /**
     * 一个任务的状态。
     *
     * @param id 任务 id（前端轮询用）
     * @param sessionId 源会话
     * @param userId 发起人
     */
    public record Task(
            String id,
            Long sessionId,
            Long userId,
            Status status,
            String step,
            int percent,
            Long agentId,
            String agentName,
            String error,
            Instant createdAt,
            Instant updatedAt) {

        Task with(Status s, String step, int percent) {
            return new Task(
                    id, sessionId, userId, s, step, percent, agentId, agentName, error, createdAt, Instant.now());
        }

        Task done(Long agentId, String agentName) {
            return new Task(
                    id, sessionId, userId, Status.DONE, "已完成", 100, agentId, agentName, null, createdAt, Instant.now());
        }

        Task failed(String error) {
            return new Task(
                    id, sessionId, userId, Status.FAILED, "失败", percent, null, null, error, createdAt, Instant.now());
        }
    }

    /** 任务状态。 */
    public enum Status {
        /** 排队/刚提交。 */
        PENDING,
        /** 正在执行。 */
        RUNNING,
        /** 完成（agentId 有效）。 */
        DONE,
        /** 失败（error 有值）。 */
        FAILED
    }

    /**
     * 提交一个任务并异步执行。
     *
     * @param userId 发起人
     * @param sessionId 源会话
     * @param work 实际工作：接收一个「进度回调」，返回建好的 Agent id 与名称
     * @return 任务 id；若该用户已有过多任务在跑则返回 {@code null}
     */
    public String submit(Long userId, Long sessionId, Work work) {
        AtomicInteger running = runningPerUser.computeIfAbsent(userId, k -> new AtomicInteger());
        if (running.incrementAndGet() > MAX_RUNNING_PER_USER) {
            running.decrementAndGet();
            log.info("用户 {} 的转出任务已达上限（{}），拒绝新任务", userId, MAX_RUNNING_PER_USER);
            return null;
        }

        pruneExpired();
        String id = UUID.randomUUID().toString().replace("-", "");
        Task initial = new Task(
                id, sessionId, userId, Status.PENDING, "排队中", 0, null, null, null, Instant.now(), Instant.now());
        tasks.put(id, initial);

        executor.execute(() -> {
            try {
                update(id, t -> t.with(Status.RUNNING, "正在读取会话内容", 10));
                Result r = work.run((step, percent) -> update(id, t -> t.with(Status.RUNNING, step, percent)));
                update(id, t -> t.done(r.agentId(), r.agentName()));
            } catch (Exception e) {
                log.warn("转出 Agent 任务 {} 失败: {}", id, e.getMessage(), e);
                update(id, t -> t.failed(e.getMessage() == null ? "未知错误" : e.getMessage()));
            } finally {
                runningPerUser.computeIfAbsent(userId, k -> new AtomicInteger()).decrementAndGet();
            }
        });
        return id;
    }

    /** 查询任务；不存在或不属于该用户时返回 {@code null}。 */
    public Task get(String id, Long userId) {
        Task t = tasks.get(id);
        if (t == null || userId == null || !userId.equals(t.userId())) {
            return null;
        }
        return t;
    }

    private void update(String id, java.util.function.UnaryOperator<Task> fn) {
        tasks.computeIfPresent(id, (k, v) -> fn.apply(v));
    }

    /** 清理过期任务，避免 map 随运行时间增长。 */
    private void pruneExpired() {
        Instant cutoff = Instant.now().minusMillis(KEEP_MILLIS);
        tasks.entrySet().removeIf(e -> e.getValue().createdAt().isBefore(cutoff));
    }

    /** 任务的实际工作。 */
    @FunctionalInterface
    public interface Work {
        /**
         * @param progress 进度回调（步骤描述 + 百分比）
         */
        Result run(Progress progress);
    }

    /** 进度回调。 */
    @FunctionalInterface
    public interface Progress {
        void step(String label, int percent);
    }

    /** 工作结果。 */
    public record Result(Long agentId, String agentName) {}
}
