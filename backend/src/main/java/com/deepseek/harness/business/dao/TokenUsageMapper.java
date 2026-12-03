package com.deepseek.harness.business.dao;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.deepseek.harness.business.pojo.entity.TokenUsage;
import java.util.List;
import java.util.Map;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

/** Token 消耗记录 Mapper。 */
@Mapper
public interface TokenUsageMapper extends BaseMapper<TokenUsage> {

    /**
     * 按天聚合的消耗趋势（后台图表用）。
     *
     * <p>用 {@code DATE(created_at)} 分组：后台看的是「每天花了多少」，
     * 更细的粒度（小时）在几十万行规模下既没人看、又拖慢查询。
     *
     * @param days 取最近多少天（含今天）
     */
    @Select("SELECT DATE(created_at) AS day, "
            + "SUM(prompt_tokens) AS promptTokens, "
            + "SUM(completion_tokens) AS completionTokens, "
            + "SUM(total_tokens) AS totalTokens, "
            + "COUNT(*) AS calls "
            + "FROM token_usage "
            + "WHERE created_at >= DATE_SUB(CURDATE(), INTERVAL #{days} DAY) "
            + "GROUP BY DATE(created_at) ORDER BY day ASC")
    List<Map<String, Object>> dailyTrend(@Param("days") int days);

    /**
     * 按模型聚合的消耗分布（后台图表用）。
     *
     * <p>比起「按用户」，按模型看更能回答「钱花在哪个模型上」；
     * 模型名为空的行归并为「(未记录)」，避免图表出现空白项。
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
}
