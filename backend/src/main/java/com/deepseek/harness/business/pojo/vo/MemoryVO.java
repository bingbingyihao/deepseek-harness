package com.deepseek.harness.business.pojo.vo;

import com.deepseek.harness.business.pojo.entity.AgentMemory;
import com.deepseek.harness.business.service.MemoryService;
import java.time.LocalDateTime;
import lombok.Data;

/** 记忆视图对象（供设置-记忆页面展示）。 */
@Data
public class MemoryVO {

    private Long id;

    private String category;

    /** 分类中文标签（前端直接展示，避免前后端各维护一份映射）。 */
    private String categoryLabel;

    private String content;

    /** 被重复确认的次数。 */
    private Integer hits;

    private Boolean enabled;

    /** 首次来源会话 id（可跳回该会话核查记忆来源）。 */
    private Long sourceSessionId;

    private LocalDateTime createdAt;

    private LocalDateTime updatedAt;

    /** 最近一次被注入到上下文的时间。 */
    private LocalDateTime lastUsedAt;

    public static MemoryVO of(AgentMemory memory) {
        MemoryVO vo = new MemoryVO();
        vo.setId(memory.getId());
        vo.setCategory(memory.getCategory());
        vo.setCategoryLabel(MemoryService.categoryLabel(memory.getCategory()));
        vo.setContent(memory.getContent());
        vo.setHits(memory.getHits());
        vo.setEnabled(memory.getEnabled() != null && memory.getEnabled() == 1);
        vo.setSourceSessionId(memory.getSourceSessionId());
        vo.setCreatedAt(memory.getCreatedAt());
        vo.setUpdatedAt(memory.getUpdatedAt());
        vo.setLastUsedAt(memory.getLastUsedAt());
        return vo;
    }
}
