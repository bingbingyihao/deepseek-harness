package com.deepseek.harness.business.session;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.stereotype.Component;

/**
 * Redis 会话存储实现。
 *
 * <h2>数据结构</h2>
 *
 * <pre>
 * sess:{sid}        → Hash { userId, username, tokenVersion, createdAt, lastSeenAt }
 *                     TTL = auth-token-ttl-hours
 * sess:user:{uid}   → Set&lt;sid&gt;   （用户会话索引，TTL 同会话）
 * </pre>
 *
 * <p><b>为什么要用户索引</b>：「按用户强制下线」需要能枚举该用户的所有会话。
 * 没有它就只能 {@code SCAN sess:*} 全库扫描——生产环境绝不可接受。
 *
 * <h2>续期的原子性</h2>
 *
 * <p>「判断剩余 TTL → 决定是否续期」必须是原子的，否则并发请求会各续一次。
 * 结果虽无害（TTL 都设为满值）但会放大写入；更重要的是，
 * 「读 TTL 再写」这种两步操作在 Redis 客户端重连时可能读到过期状态。
 * 因此用 Lua 把整个过程包成一次调用。
 *
 * <h2>故障语义</h2>
 *
 * <p>所有 Redis 异常都包装成 {@link SessionStoreUnavailableException}，
 * <b>绝不返回 null</b>——null 的语义是「确认不存在」（401），
 * 而故障必须是 503。这两者混淆会导致 Redis 抖动时全员被踢回登录页。
 */
@Slf4j
@Component
public class RedisSessionStore implements SessionStore {

    /** 会话 key 前缀。 */
    static final String SESSION_PREFIX = "sess:";

    /** 用户会话索引 key 前缀。 */
    static final String USER_INDEX_PREFIX = "sess:user:";

    /**
     * 续期脚本：只在剩余 TTL 低于阈值时把 TTL 重置回满值，并更新 lastSeenAt。
     *
     * <p>返回 1 表示做了续期，0 表示没续（还早）。
     */
    private static final String TOUCH_LUA =
            """
            local key        = KEYS[1]
            local ttlMs      = tonumber(ARGV[1])
            local threshold  = tonumber(ARGV[2])
            local now        = ARGV[3]

            if redis.call('EXISTS', key) == 0 then
              return -1
            end

            redis.call('HSET', key, 'lastSeenAt', now)

            if threshold <= 0 then
              return 0
            end

            local remain = redis.call('PTTL', key)
            -- remain < 0 表示 key 没有 TTL（异常状态）：顺手补上一个，避免永不过期
            if remain < 0 or remain < ttlMs * threshold then
              redis.call('PEXPIRE', key, ttlMs)
              return 1
            end
            return 0
            """;

    private static final DefaultRedisScript<Long> TOUCH_SCRIPT = new DefaultRedisScript<>(TOUCH_LUA, Long.class);

    private final StringRedisTemplate redis;

    public RedisSessionStore(StringRedisTemplate redis) {
        this.redis = redis;
    }

    @Override
    public SessionRecord create(String sid, Long userId, String username, int tokenVersion, long ttlMillis) {
        long now = System.currentTimeMillis();
        String key = sessionKey(sid);
        String indexKey = userIndexKey(userId);
        try {
            // 用 Pipeline 之外的简单写法：一条 HMSET + 两条 PEXPIRE + 一条 SADD。
            // 会话创建是低频操作（只在登录时），无需为它引入 pipeline 的复杂度。
            redis.opsForHash()
                    .putAll(
                            key,
                            java.util.Map.of(
                                    "userId", String.valueOf(userId),
                                    "username", username == null ? "" : username,
                                    "tokenVersion", String.valueOf(tokenVersion),
                                    "createdAt", String.valueOf(now),
                                    "lastSeenAt", String.valueOf(now)));
            redis.expire(key, java.time.Duration.ofMillis(ttlMillis));

            redis.opsForSet().add(indexKey, sid);
            // 索引 TTL 与会话一致：会话过期后索引项已无意义，靠 TTL 自然收敛。
            // 注意 Set 是共享的，续期某条会话时不能直接刷新索引 TTL（会延长其它已过期项的寿命），
            // 这里只在创建时设置一个上限值，过期项靠 revoke/revokeAll 清理。
            redis.expire(indexKey, java.time.Duration.ofMillis(ttlMillis));

            return new SessionRecord(sid, userId, username, tokenVersion, now, now);
        } catch (RuntimeException e) {
            throw unavailable("创建会话失败", e);
        }
    }

    @Override
    public SessionRecord find(String sid) {
        if (sid == null || sid.isBlank()) {
            return null;
        }
        String key = sessionKey(sid);
        java.util.Map<Object, Object> raw;
        try {
            raw = redis.opsForHash().entries(key);
        } catch (RuntimeException e) {
            // 关键：不能返回 null。null = 「确认不存在」= 401，而这是「无法确认」= 503
            throw unavailable("查询会话失败", e);
        }
        if (raw == null || raw.isEmpty()) {
            return null;
        }
        Long userId = parseLong(raw.get("userId"));
        if (userId == null) {
            // 数据残缺：按不存在处理（不是故障），并顺手清掉，避免脏数据一直留着
            log.warn("会话 {} 的 userId 字段缺失，已按不存在处理并清理", sid);
            revoke(sid);
            return null;
        }
        return new SessionRecord(
                sid,
                userId,
                str(raw.get("username")),
                (int) parseLongOr(raw.get("tokenVersion"), 0),
                parseLongOr(raw.get("createdAt"), 0L),
                parseLongOr(raw.get("lastSeenAt"), 0L));
    }

    @Override
    public void touch(String sid, long ttlMillis, double renewThreshold) {
        if (sid == null || sid.isBlank()) {
            return;
        }
        try {
            Long result = redis.execute(
                    TOUCH_SCRIPT,
                    List.of(sessionKey(sid)),
                    String.valueOf(ttlMillis),
                    String.valueOf(renewThreshold),
                    String.valueOf(System.currentTimeMillis()));
            if (result != null && result == -1L) {
                // 会话刚被删（并发登出）：不报错，上层下一次请求会拿到 401
                log.debug("会话 {} 在续期时已不存在", sid);
            }
        } catch (RuntimeException e) {
            // 续期失败不影响本次请求（会话此刻仍然有效），只记日志。
            // 若长时间失败，用户会在原 TTL 到期后需要重新登录——可接受。
            log.warn("[会话] 续期失败（本次请求不受影响）: {}", e.getMessage());
        }
    }

    @Override
    public void revoke(String sid) {
        if (sid == null || sid.isBlank()) {
            return;
        }
        String key = sessionKey(sid);
        try {
            Object userIdRaw = redis.opsForHash().get(key, "userId");
            Long userId = userIdRaw == null ? null : parseLong(userIdRaw);
            redis.delete(key);
            if (userId != null) {
                String indexKey = userIndexKey(userId);
                redis.opsForSet().remove(indexKey, sid);
                // 索引空了就删掉，避免空 Set 永久堆积
                Long size = redis.opsForSet().size(indexKey);
                if (size != null && size == 0) {
                    redis.delete(indexKey);
                }
            }
        } catch (RuntimeException e) {
            throw unavailable("吊销会话失败", e);
        }
    }

    @Override
    public int revokeAllOfUser(Long userId) {
        if (userId == null) {
            return 0;
        }
        String indexKey = userIndexKey(userId);
        try {
            Set<String> sids = redis.opsForSet().members(indexKey);
            if (sids == null || sids.isEmpty()) {
                redis.delete(indexKey);
                return 0;
            }
            List<String> keys = new ArrayList<>();
            sids.forEach(sid -> keys.add(sessionKey(sid)));
            redis.delete(keys);
            redis.delete(indexKey);
            return keys.size();
        } catch (RuntimeException e) {
            throw unavailable("吊销用户会话失败", e);
        }
    }

    @Override
    public List<String> listOfUser(Long userId) {
        if (userId == null) {
            return List.of();
        }
        try {
            Set<String> sids = redis.opsForSet().members(userIndexKey(userId));
            return sids == null ? List.of() : new ArrayList<>(sids);
        } catch (RuntimeException e) {
            throw unavailable("列出用户会话失败", e);
        }
    }

    private static String sessionKey(String sid) {
        return SESSION_PREFIX + sid;
    }

    private static String userIndexKey(Long userId) {
        return USER_INDEX_PREFIX + userId;
    }

    private static SessionStoreUnavailableException unavailable(String what, RuntimeException cause) {
        return new SessionStoreUnavailableException(what + ": " + cause.getMessage(), cause);
    }

    private static String str(Object value) {
        return value == null ? null : String.valueOf(value);
    }

    private static Long parseLong(Object value) {
        if (value == null) {
            return null;
        }
        try {
            return Long.parseLong(String.valueOf(value).trim());
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private static long parseLongOr(Object value, long fallback) {
        Long parsed = parseLong(value);
        return parsed == null ? fallback : parsed;
    }
}
