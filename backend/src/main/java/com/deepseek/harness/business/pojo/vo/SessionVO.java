package com.deepseek.harness.business.pojo.vo;

import java.time.LocalDateTime;
import lombok.AllArgsConstructor;
import lombok.Data;

/** 会话视图对象：time 为相对时间的展示文本（如「10 分钟前」）。 */
@Data
@AllArgsConstructor
public class SessionVO {

    private Long id;

    private String uuid;

    private String title;

    /** 会话级权限覆盖；为空表示跟随全局配置（仅 ChatStreamService 判断时作全局回退）。 */
    private String permission;

    /** 所属工作区 id（按路径复用；会话无工作区时为 null）。 */
    private Long workspaceId;

    private String time;

    private LocalDateTime updatedAt;
}
