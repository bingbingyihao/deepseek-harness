package com.deepseek.harness.business.dao;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.deepseek.harness.business.pojo.entity.AgentGrant;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;

/** Agent 授权表 Mapper。 */
@Mapper
public interface AgentGrantMapper extends BaseMapper<AgentGrant> {

    /**
     * 幂等授权：已存在则忽略（不会因重复发布报唯一键冲突）。
     *
     * <p>为什么用 {@code INSERT IGNORE} 而不是先查后插：发布时可能是「全量覆盖」
     * 语义，逐个先查再插在并发下会互相打架；交给唯一键裁决更可靠。
     */
    @Insert(
            """
            INSERT IGNORE INTO agent_grant (agent_id, user_id, granted_by)
            VALUES (#{agentId}, #{userId}, #{grantedBy})
            """)
    int grantIgnore(@Param("agentId") Long agentId, @Param("userId") Long userId, @Param("grantedBy") Long grantedBy);
}
