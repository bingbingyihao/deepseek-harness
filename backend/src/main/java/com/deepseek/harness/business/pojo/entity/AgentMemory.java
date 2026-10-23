package com.deepseek.harness.business.pojo.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import java.time.LocalDateTime;
import lombok.Data;

/**
 * 全局记忆实体（设置-记忆：跨会话的长期用户偏好）。
 *
 * <p>与 {@code skill} 的区别：技能是用户<b>显式手写</b>的规则，记忆是系统从对话里
 * <b>自动提炼</b>的用户画像——因此记忆必须可查看、可编辑、可删除，由人工兜底纠正误记。
 */
@Data
@TableName("agent_memory")
public class AgentMemory {

    @TableId(type = IdType.AUTO)
    private Long id;

    /** 归属范围（单用户场景固定 default）。 */
    private String scope;

    /** 分类：preference / habit / env / tool。 */
    private String category;

    /** 记忆内容（一句可读的偏好）。 */
    private String content;

    /** 归一化后 SHA-256，用于去重。 */
    private String contentHash;

    /** 被重复记录/确认的次数（页面展示与注入排序依据）。 */
    private Integer hits;

    /** 是否参与注入：1 是 / 0 否。 */
    private Integer enabled;

    /** 首次来源会话 id（页面可跳转核查）。 */
    private Long sourceSessionId;

    private LocalDateTime createdAt;

    private LocalDateTime updatedAt;

    /** 最近一次注入到上下文的时间。 */
    private LocalDateTime lastUsedAt;
}
