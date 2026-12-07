package com.deepseek.harness.business.pojo.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import java.time.LocalDateTime;
import lombok.Data;

/**
 * Agent 使用授权（一行 = 「这个 Agent 允许这个用户打开」）。
 *
 * <p><b>为什么单独一张表而不是在 {@link Agent} 上存一个 userIds 字段</b>：
 *
 * <ul>
 *   <li>授权是<b>多次、可撤销</b>的操作（今天给 A，明天收回 A 加 B），
 *       存成一段 JSON 就得每次读-改-写整个数组，并发下必然互相覆盖；</li>
 *   <li>「我能用哪些 Agent」是对话页的首页查询，需要索引，JSON 里的值查不动；</li>
 *   <li>授权要留「谁给的」这一列（{@link #grantedBy}），内嵌 JSON 表达不了。</li>
 * </ul>
 *
 * <p>唯一键 {@code (agent_id, user_id)} 保证重复发布不会产生多行——
 * 重复插入用 {@code INSERT IGNORE} 语义（见 {@code AgentGrantMapper}）。
 */
@Data
@TableName("agent_grant")
public class AgentGrant {

    @TableId(type = IdType.AUTO)
    private Long id;

    /** 被授权的 Agent（agent.id）。 */
    private Long agentId;

    /** 被授权使用者（sys_user.id）。 */
    private Long userId;

    /** 授权操作人（sys_user.id）：出问题时要能查到「谁把他加进来的」。 */
    private Long grantedBy;

    private LocalDateTime createdAt;
}
