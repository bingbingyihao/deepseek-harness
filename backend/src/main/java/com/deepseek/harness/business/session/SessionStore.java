package com.deepseek.harness.business.session;

import java.util.List;

/**
 * 会话存储抽象。
 *
 * <p><b>为什么要接口</b>：单测需要脱离 Redis（CI 不一定有），而生产实现必须是 Redis
 * （跨实例共享 + 重启不掉登录）。把两者隔开，上层逻辑（AuthFilter、AuthController）
 * 就能用内存实现完整验证。
 *
 * <p><b>实现方必须区分三种结果</b>，这是本分支最重要的契约：
 *
 * <ul>
 *   <li>{@link #find} 返回会话 → 认证通过；</li>
 *   <li>{@link #find} 返回 {@code null} → <b>确认不存在</b>（已登出 / 被吊销 / 从未签发）→ 401；</li>
 *   <li>{@link #find} 抛 {@link SessionStoreUnavailableException} → <b>无法确认</b> → 503。</li>
 * </ul>
 *
 * <p>把「不存在」与「查不到」混为一谈会直接产出错误行为：
 * Redis 抖动时若当成「不存在」，终端用户会被清掉登录态、跳回登录页，
 * 而他们的令牌其实是好的——这既是误导，也造成全员重新登录。
 */
public interface SessionStore {

    /**
     * 创建会话并写入索引。
     *
     * @param sid 会话 id（调用方生成，便于令牌签发与存储使用同一个值）
     * @param ttlMillis 有效期
     * @return 写入的会话记录
     * @throws SessionStoreUnavailableException Redis 不可用
     */
    SessionRecord create(String sid, Long userId, String username, int tokenVersion, long ttlMillis);

    /**
     * 查询会话。
     *
     * @return 会话记录；<b>确认不存在</b>时返回 {@code null}
     * @throws SessionStoreUnavailableException Redis 不可用（调用方应返回 503）
     */
    SessionRecord find(String sid);

    /**
     * 刷新最近使用时间，并在剩余 TTL 低于阈值时续期到满值。
     *
     * <p>这是「活跃用户不掉线」的实现。必须<b>只在必要时写</b>——
     * 每个请求都写 Redis 会把写放大到不可接受的程度（SSE 心跳、会话列表轮询等）。
     *
     * @param ttlMillis 满值 TTL
     * @param renewThreshold 剩余 TTL 低于 {@code ttlMillis × renewThreshold} 时续期；
     *     &lt;=0 表示不续期
     */
    void touch(String sid, long ttlMillis, double renewThreshold);

    /**
     * 吊销单个会话（登出）。
     *
     * <p>必须同时从用户索引里移除，否则「按用户强制下线」会漏掉已登出的会话。
     */
    void revoke(String sid);

    /**
     * 吊销某个用户的全部会话（强制下线 / 改密 / 停用账号）。
     *
     * @return 被吊销的会话数
     */
    int revokeAllOfUser(Long userId);

    /** 列出某用户当前的会话 id（后台「在线设备」用；本分支仅测试与排障使用）。 */
    List<String> listOfUser(Long userId);

    /**
     * 会话存储不可用。
     *
     * <p>用受检异常的替代品（RuntimeException）是因为调用点都在过滤器/Controller 里，
     * 逐层声明会让签名噪音过大；但语义上它是「基础设施故障」，必须在最外层转成 503，
     * 不能被当成 401 或 500。
     */
    class SessionStoreUnavailableException extends RuntimeException {
        public SessionStoreUnavailableException(String message, Throwable cause) {
            super(message, cause);
        }
    }
}
