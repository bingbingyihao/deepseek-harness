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

    /**
     * 绑定的远程服务器 id；null 表示未绑定（此时 ssh_* 工具拒绝执行）。
     *
     * <p>仅回 id 与名称，<b>不回任何主机/账号/密码信息</b>：前端只需要展示「当前操作哪台机器」。
     */
    private Long serverId;

    /** 绑定的服务器展示名（便于前端直接渲染；服务器被删时为 null）。 */
    private String serverName;

    private String time;

    private LocalDateTime updatedAt;

    /** 兼容既有构造（无服务器绑定）。 */
    public SessionVO(
            Long id,
            String uuid,
            String title,
            String permission,
            Long workspaceId,
            String time,
            LocalDateTime updatedAt) {
        this(id, uuid, title, permission, workspaceId, null, null, time, updatedAt);
    }
}
