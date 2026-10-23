package com.deepseek.harness.business.dao;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.deepseek.harness.business.pojo.entity.AgentMemory;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Update;

@Mapper
public interface AgentMemoryMapper extends BaseMapper<AgentMemory> {

    /**
     * 原子累加命中次数（去重命中时调用）。
     *
     * <p>刻意用 SQL 自增而不是「读出来 +1 再写回」：记忆写入来自对话线程，
     * 同一条偏好可能被并发写入，读改写会丢更新。
     */
    @Update("UPDATE agent_memory SET hits = hits + 1 WHERE id = #{id}")
    int incrementHits(@Param("id") Long id);

    /** 批量标记最近一次被注入的时间（常驻注入后调用，供页面展示「最近使用」）。 */
    @Update("<script>UPDATE agent_memory SET last_used_at = NOW() WHERE id IN "
            + "<foreach collection='ids' item='id' open='(' separator=',' close=')'>#{id}</foreach></script>")
    int touchLastUsed(@Param("ids") java.util.List<Long> ids);
}
