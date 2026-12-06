package com.deepseek.harness.business.rate;

/**
 * 限流规则的声明式清单。
 *
 * <p><b>这里是「什么算滥用」的唯一出处</b>。改限额请改这里，不要在各 Controller 里写魔法数字。
 *
 * <p>规则自检见 {@code RateLimitRulesTest}：容量必须为正、id 唯一、failClosed 与用途一致。
 */
public final class RateLimitRules {

    private RateLimitRules() {}

    /**
     * 登录失败 —— 按客户端 IP。
     *
     * <p>10 次 / 15 分钟。给 10 次是因为正常用户可能真的记混了几个口令；
     * 同时 15 分钟窗口让「每秒试一次」的脚本在 10 次后必须停手。
     *
     * <p>{@code failClosed = true}：Redis 挂了宁可暂时登不上，也不能让对方无限撞库。
     */
    public static final RateLimitRule LOGIN_IP = new RateLimitRule("login:ip", 10, 900, true);

    /**
     * 登录失败 —— 按账号（小写）。
     *
     * <p>5 次 / 15 分钟。比 IP 更严：同一个账号是攻击者的目标，而 IP 可以换。
     *
     * <p><b>key 必须用 toLowerCase</b>：库的排序规则大小写不敏感，
     * 若按原样做 key，{@code Admin} 与 {@code admin} 是两个桶，等于把限额翻倍。
     */
    public static final RateLimitRule LOGIN_ACCOUNT = new RateLimitRule("login:account", 5, 900, true);

    /**
     * 修改口令失败 —— 按用户 id。
     *
     * <p>该接口需要旧口令，等于给了「拿着别人令牌试口令」的通道。
     * {failClosed = true}：它同样能验证凭证，归入登录类。
     */
    public static final RateLimitRule PASSWORD_ACCOUNT = new RateLimitRule("password:account", 5, 900, true);

    /**
     * 生成任务并发 —— 按用户 id。
     *
     * <p><b>语义是「同时有几个在跑」，不是「每分钟几次」</b>：一条消息可能让 agent 跑 5 分钟，
     * 正常用户不会中途再发；而「连续追问 4 个短问题」是正常用法，
     * 用速率去限会把它拦掉。所以这里配的是并发计数（见 {@code ChatConcurrencyGuard}），
     * capacity 即「同时进行中的任务上限」。
     *
     * <p>{@code failClosed = false}：限流组件故障不该让用户无法对话。
     */
    public static final RateLimitRule CHAT_CONCURRENT = new RateLimitRule("chat:running", 3, 1800, false);

    /**
     * SSE 长连接数 —— 按用户 id。
     *
     * <p><b>这一条比请求限流更关键</b>：SSE 是常驻连接，不需要高频率，
     * 一个脚本开几千条就能把 Tomcat 线程（默认 200）与内存耗光。
     *
     * <p>capacity 即「单用户同时允许几条长连接」。20 条足够覆盖
     * 「多个标签页 + 会话续播 + 群事件流」的正常组合。
     */
    public static final RateLimitRule SSE_CONNECTIONS = new RateLimitRule("sse:conn", 20, 1800, false);

    /** 全部规则（供自检与启动日志遍历）。 */
    public static RateLimitRule[] all() {
        return new RateLimitRule[] {LOGIN_IP, LOGIN_ACCOUNT, PASSWORD_ACCOUNT, CHAT_CONCURRENT, SSE_CONNECTIONS};
    }
}
