package com.deepseek.harness.business.pojo.dto;

import lombok.Data;

/** 记忆保存请求体（页面手动新增 / 编辑；字段可只传需要修改的）。 */
@Data
public class MemorySaveDTO {

    /** 记忆内容（一句可读的偏好，不超过 MemoryService.MAX_CONTENT_CHARS）。 */
    private String content;

    /** 分类：preference / habit / env / tool。 */
    private String category;

    /** 是否参与注入（仅编辑时使用；null 表示不修改）。 */
    private Boolean enabled;
}
