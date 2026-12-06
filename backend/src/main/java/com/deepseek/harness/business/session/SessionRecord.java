package com.deepseek.harness.business.session;

/**
 * 一条已登录会话。
 *
 * @param sid 会话 id（随机生成，令牌载荷里的 {@code sid}）
 * @param userId 归属用户 id
 * @param username 登录名快照（只用于日志与展示，<b>权限判定一律回库查</b>）
 * @param tokenVersion 签发时的令牌版本：改密后 +1，旧会话随即失效
 * @param createdAt 创建时间（毫秒时间戳）
 * @param lastSeenAt 最近一次使用时间（毫秒时间戳，续期时更新）
 */
public record SessionRecord(
        String sid, Long userId, String username, int tokenVersion, long createdAt, long lastSeenAt) {

    /** 每次校验通过后刷新 lastSeenAt（其余字段不变）。 */
    public SessionRecord touched(long nowMillis) {
        return new SessionRecord(sid, userId, username, tokenVersion, createdAt, nowMillis);
    }
}
