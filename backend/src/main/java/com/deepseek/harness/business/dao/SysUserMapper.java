package com.deepseek.harness.business.dao;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.deepseek.harness.business.pojo.entity.SysUser;
import java.util.List;
import java.util.Map;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Select;

/** 系统用户 Mapper。 */
@Mapper
public interface SysUserMapper extends BaseMapper<SysUser> {

    /**
     * 后台首页的概览数字。
     *
     * <p>一次查询返回全部计数，而不是前端打 4 个接口：这些数字同屏展示，
     * 分开查会出现「用户数已经变了、会话数还是旧的」这种自相矛盾的画面。
     */
    @Select("SELECT "
            + "(SELECT COUNT(*) FROM sys_user) AS totalUsers, "
            + "(SELECT COUNT(*) FROM sys_user WHERE status = 1) AS enabledUsers, "
            + "(SELECT COUNT(*) FROM sys_user WHERE role = 'admin') AS adminUsers, "
            + "(SELECT COUNT(*) FROM chat_session WHERE deleted_at IS NULL) AS totalSessions, "
            + "(SELECT COUNT(*) FROM chat_message) AS totalMessages, "
            + "(SELECT COALESCE(SUM(total_tokens), 0) FROM token_usage) AS totalTokens, "
            + "(SELECT COUNT(*) FROM token_usage) AS totalLlmCalls")
    Map<String, Object> overviewCounts();

    /**
     * 「哪个用户消耗最多」排行榜（后台概览用）。
     *
     * <p>按 total_tokens 倒序取前 N；username 为空的（历史未登录数据）单独归并成一行，
     * 否则会出现一堆空名字把排行榜挤满。
     */
    @Select("SELECT COALESCE(NULLIF(username, ''), '(未记录)') AS username, "
            + "COALESCE(user_id, 0) AS userId, "
            + "SUM(prompt_tokens) AS promptTokens, "
            + "SUM(completion_tokens) AS completionTokens, "
            + "SUM(total_tokens) AS totalTokens, "
            + "COUNT(*) AS calls "
            + "FROM token_usage GROUP BY COALESCE(NULLIF(username, ''), '(未记录)'), COALESCE(user_id, 0) "
            + "ORDER BY totalTokens DESC LIMIT #{limit}")
    List<Map<String, Object>> topTokenConsumers(int limit);
}
