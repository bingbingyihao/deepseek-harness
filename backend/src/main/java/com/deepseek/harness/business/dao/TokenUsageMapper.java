package com.deepseek.harness.business.dao;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.deepseek.harness.business.pojo.entity.TokenUsage;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

/**
 * Token 消耗记录 Mapper。
 *
 * <h2>为什么这里的时间边界都由 Java 传参，而不用 {@code CURDATE()} / {@code DATE_SUB()}</h2>
 *
 * <p>原先的按天聚合写成 {@code WHERE created_at >= DATE_SUB(CURDATE(), INTERVAL #{days} DAY)}
 * 加 {@code GROUP BY DATE(created_at)}。这套写法只有 MySQL 认：
 *
 * <ul>
 *   <li>{@code CURDATE()} 在 H2 里不存在（H2 是 {@code CURRENT_DATE}）；</li>
 *   <li>{@code DATE_SUB(x, INTERVAL n DAY)} 是 MySQL 的方言，H2 不接受这个语法；</li>
 *   <li>{@code DATE(x)} 在 H2 里同样没有，需要写 {@code CAST(x AS DATE)}。</li>
 * </ul>
 *
 * <p>结果就是：一旦切到 H2 兜底模式（{@code harness.db.type=h2}），后台仪表盘与
 * 个人中心的消耗图表会直接报错——而这恰恰是「MySQL 装不上、临时用 H2 跑起来」时
 * 最需要能看到的东西。改成「Java 算好起始时间 + ANSI 的 {@code CAST(... AS DATE)}」后，
 * 两个库都能跑，且聚合语义完全一致（{@code CAST} 到 DATE 就是按天分组）。
 *
 * <p>{@code CAST(ts AS DATE)} 是 SQL 标准写法，MySQL 与 H2 都支持；不用
 * {@code DATE(ts)} 也不用 {@code TRUNC(ts)}，正是为了让两库共用同一条 SQL。
 */
@Mapper
public interface TokenUsageMapper extends BaseMapper<TokenUsage> {

    /**
     * 按天聚合的消耗趋势（后台图表用）。
     *
     * <p>用「截断到天」分组：后台看的是「每天花了多少」，更细的粒度（小时）
     * 在几十万行规模下既没人看、又拖慢查询。
     *
     * @param from 统计起点（含）；由调用方算出 {@code 今天 00:00 往前推 N 天}，
     *     不再依赖数据库的 {@code CURDATE()}
     */
    @Select("SELECT CAST(created_at AS DATE) AS day, "
            + "SUM(prompt_tokens) AS promptTokens, "
            + "SUM(completion_tokens) AS completionTokens, "
            + "SUM(total_tokens) AS totalTokens, "
            + "COUNT(*) AS calls "
            + "FROM token_usage "
            + "WHERE created_at >= #{from} "
            + "GROUP BY CAST(created_at AS DATE) ORDER BY day ASC")
    List<Map<String, Object>> dailyTrend(@Param("from") LocalDateTime from);

    /**
     * 按模型聚合的消耗分布（后台图表用）。
     *
     * <p>比起「按用户」，按模型看更能回答「钱花在哪个模型上」；
     * 模型名为空的行归并为「(未记录)」，避免图表出现空白项。
     *
     * <p>{@code COALESCE(NULLIF(...))} 两库通用，故保持不变。
     */
    @Select("SELECT COALESCE(NULLIF(model, ''), '(未记录)') AS model, "
            + "SUM(prompt_tokens) AS promptTokens, "
            + "SUM(completion_tokens) AS completionTokens, "
            + "SUM(total_tokens) AS totalTokens, "
            + "COUNT(*) AS calls "
            + "FROM token_usage GROUP BY COALESCE(NULLIF(model, ''), '(未记录)') "
            + "ORDER BY totalTokens DESC")
    List<Map<String, Object>> byModel();

    /** 消耗最多的前 N 个用户（按总量倒序）。 */
    @Select("SELECT COALESCE(NULLIF(username, ''), '(未记录)') AS username, "
            + "COALESCE(user_id, 0) AS userId, "
            + "SUM(prompt_tokens) AS promptTokens, "
            + "SUM(completion_tokens) AS completionTokens, "
            + "SUM(total_tokens) AS totalTokens, "
            + "COUNT(*) AS calls "
            + "FROM token_usage GROUP BY COALESCE(NULLIF(username, ''), '(未记录)'), COALESCE(user_id, 0) "
            + "ORDER BY SUM(total_tokens) DESC LIMIT #{limit}")
    List<Map<String, Object>> topUsers(@Param("limit") int limit);

    /**
     * 对指定列求和。
     *
     * <p>列名由服务层传入常量，不来自外部输入；仍用白名单校验一次，
     * 避免将来被改成「把参数拼进 SQL」时无声无息地变成注入点。
     */
    @Select("SELECT COALESCE(SUM(${column}), 0) FROM token_usage")
    long sumField(@Param("column") String column);

    /** 总调用次数。 */
    @Select("SELECT COUNT(*) FROM token_usage")
    long countAll();

    // ================= 按用户维度的聚合（个人中心的 token 消耗） =================
    //
    // 与上面的全局聚合刻意分开写，而不是给原查询加一个「可空 userId」参数：
    // 分组聚合里的 user_id 一旦作为可选条件，SQL 就要靠 <script> 动态拼，
    // 而这段 SQL 是注解式字符串，很容易在拼接时把 WHERE 和 GROUP BY 的关系搞错
    // （例如条件加在聚合之后，结果静默算错却仍然返回 200）。
    // 分开写的代价只是几行重复，换来的是每条查询都只有一种确定的语义。

    /** 指定用户的汇总（个人中心顶部卡片）。 */
    @Select("SELECT COALESCE(SUM(prompt_tokens), 0) AS promptTokens, "
            + "COALESCE(SUM(completion_tokens), 0) AS completionTokens, "
            + "COALESCE(SUM(cache_hit_tokens), 0) AS cacheHitTokens, "
            + "COALESCE(SUM(total_tokens), 0) AS totalTokens, "
            + "COUNT(*) AS calls, "
            + "COALESCE(SUM(duration_ms), 0) AS durationMs "
            + "FROM token_usage WHERE user_id = #{userId}")
    Map<String, Object> summaryOfUser(@Param("userId") Long userId);

    /** 指定用户最近 N 天的消耗趋势（{@code from} 语义同 {@link #dailyTrend}）。 */
    @Select("SELECT CAST(created_at AS DATE) AS day, "
            + "SUM(prompt_tokens) AS promptTokens, "
            + "SUM(completion_tokens) AS completionTokens, "
            + "SUM(total_tokens) AS totalTokens, "
            + "COUNT(*) AS calls "
            + "FROM token_usage "
            + "WHERE user_id = #{userId} AND created_at >= #{from} "
            + "GROUP BY CAST(created_at AS DATE) ORDER BY day ASC")
    List<Map<String, Object>> dailyTrendOfUser(@Param("userId") Long userId, @Param("from") LocalDateTime from);

    /** 指定用户按模型的消耗分布。 */
    @Select("SELECT COALESCE(NULLIF(model, ''), '(未记录)') AS model, "
            + "SUM(prompt_tokens) AS promptTokens, "
            + "SUM(completion_tokens) AS completionTokens, "
            + "SUM(total_tokens) AS totalTokens, "
            + "COUNT(*) AS calls "
            + "FROM token_usage WHERE user_id = #{userId} "
            + "GROUP BY COALESCE(NULLIF(model, ''), '(未记录)') "
            + "ORDER BY SUM(total_tokens) DESC")
    List<Map<String, Object>> byModelOfUser(@Param("userId") Long userId);

    /** 指定用户按会话的消耗排行（回答「我哪个会话最费」）。 */
    @Select("SELECT COALESCE(session_uuid, '') AS sessionUuid, "
            + "COALESCE(SUM(total_tokens), 0) AS totalTokens, "
            + "COUNT(*) AS calls "
            + "FROM token_usage WHERE user_id = #{userId} "
            + "GROUP BY COALESCE(session_uuid, '') "
            + "ORDER BY SUM(total_tokens) DESC LIMIT #{limit}")
    List<Map<String, Object>> bySessionOfUser(@Param("userId") Long userId, @Param("limit") int limit);
}
