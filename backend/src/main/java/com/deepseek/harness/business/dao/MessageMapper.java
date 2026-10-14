package com.deepseek.harness.business.dao;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.deepseek.harness.business.pojo.entity.ChatMessage;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

@Mapper
public interface MessageMapper extends BaseMapper<ChatMessage> {

    /**
     * 最近一次压缩点（role=summary）的消息 id；从未压缩过时返回 null。
     *
     * <p>用于把「上下文占用统计 / 上下文构建 / 压缩汇总」的读取范围收窄到压缩点之后，
     * 避免长会话下每次都把全部历史（含 MEDIUMTEXT 的 reasoning/tools）读进内存。
     * 走 idx_session_id 且聚合为单值常量，代价与消息条数无关。
     */
    @Select("SELECT MAX(id) FROM chat_message WHERE session_id = #{sessionId} AND role = 'summary'")
    Long selectLastSummaryId(@Param("sessionId") Long sessionId);
}
