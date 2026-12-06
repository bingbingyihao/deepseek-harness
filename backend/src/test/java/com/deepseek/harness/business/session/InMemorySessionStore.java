package com.deepseek.harness.business.session;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 内存版会话存储：<b>仅供单测</b>，生产不用。
 *
 * <p>与 {@code InMemoryRateLimiter} 同样的理由：CI 环境不一定有 Redis，
 * 但上层逻辑（AuthFilter 的三态判定、登出、强制下线）必须能测。
 *
 * <p><b>它刻意不复刻 Redis 的 TTL 语义</b>：单测关心的是「创建/查到/查不到/吊销」
 * 这些业务语义，key 过期属于 Redis 的职责。要验 TTL 与 Lua 脚本，
 * 用真实 Redis 的 {@code RedisSessionStoreIT}。
 */
public class InMemorySessionStore implements SessionStore {

    /** sid → 记录。 */
    private final Map<String, SessionRecord> sessions = new ConcurrentHashMap<>();

    /** userId → sid 集合（模拟 Redis 的 Set 索引）。 */
    private final Map<Long, Set<String>> userIndex = new ConcurrentHashMap<>();

    /** 置为 true 后所有操作都抛「存储不可用」，用于验证 503 分支。 */
    private volatile boolean down;

    public void setDown(boolean down) {
        this.down = down;
    }

    @Override
    public SessionRecord create(String sid, Long userId, String username, int tokenVersion, long ttlMillis) {
        failIfDown("创建会话失败");
        long now = System.currentTimeMillis();
        SessionRecord record = new SessionRecord(sid, userId, username, tokenVersion, now, now);
        sessions.put(sid, record);
        userIndex.computeIfAbsent(userId, k -> ConcurrentHashMap.newKeySet()).add(sid);
        return record;
    }

    @Override
    public SessionRecord find(String sid) {
        failIfDown("查询会话失败");
        if (sid == null || sid.isBlank()) {
            return null;
        }
        return sessions.get(sid);
    }

    @Override
    public void touch(String sid, long ttlMillis, double renewThreshold) {
        // 与生产实现（RedisSessionStore#touch）保持一致：续期是「尽力而为」，
        // 失败只该记日志、不该影响本次请求。这里即使处于 down 状态也静默返回。
        if (down) {
            return;
        }
        SessionRecord current = sessions.get(sid);
        if (current != null) {
            sessions.put(sid, current.touched(System.currentTimeMillis()));
        }
    }

    @Override
    public void revoke(String sid) {
        failIfDown("吊销会话失败");
        if (sid == null) {
            return;
        }
        SessionRecord removed = sessions.remove(sid);
        if (removed != null) {
            Set<String> index = userIndex.get(removed.userId());
            if (index != null) {
                index.remove(sid);
                if (index.isEmpty()) {
                    userIndex.remove(removed.userId());
                }
            }
        }
    }

    @Override
    public int revokeAllOfUser(Long userId) {
        failIfDown("吊销用户会话失败");
        if (userId == null) {
            return 0;
        }
        Set<String> index = userIndex.remove(userId);
        if (index == null || index.isEmpty()) {
            return 0;
        }
        int count = 0;
        for (String sid : new ArrayList<>(index)) {
            if (sessions.remove(sid) != null) {
                count++;
            }
        }
        return count;
    }

    @Override
    public List<String> listOfUser(Long userId) {
        failIfDown("列出用户会话失败");
        if (userId == null) {
            return List.of();
        }
        Set<String> index = userIndex.get(userId);
        return index == null ? List.of() : new ArrayList<>(index);
    }

    /** 当前会话总数（测试断言用）。 */
    public int size() {
        return sessions.size();
    }

    /** 当前索引快照（测试断言「索引没有残留空 Set」）。 */
    public Map<Long, Set<String>> indexSnapshot() {
        Map<Long, Set<String>> copy = new LinkedHashMap<>();
        userIndex.forEach((k, v) -> copy.put(k, Set.copyOf(v)));
        return copy;
    }

    private void failIfDown(String what) {
        if (down) {
            throw new SessionStoreUnavailableException(what + ": 模拟 Redis 不可用", null);
        }
    }
}
