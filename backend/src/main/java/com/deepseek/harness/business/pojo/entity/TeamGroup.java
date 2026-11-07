package com.deepseek.harness.business.pojo.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import java.time.LocalDateTime;
import lombok.Data;

/** 团队协作项目群实体。 */
@Data
@TableName("team_group")
public class TeamGroup {

    @TableId(type = IdType.AUTO)
    private Long id;

    /** 群唯一标识（URL 中使用）。 */
    private String uuid;

    private String title;

    /** 项目目标（用户建群时填写，可空）。 */
    private String goal;

    /** 群根目录（绝对路径），其下 shared/ 为共享区、sandbox/{roleKey}/ 为各角色沙箱。 */
    private String rootPath;

    /**
     * 当前阶段：requirement / design / code / test / deploy / accept / done。
     *
     * <p><b>仅用于展示与拼上下文，不参与强制卡点</b>：真实项目一定反复改需求，
     * 硬状态机会把用户卡在「回不去上一阶段」的死角里。
     */
    private String currentStage;

    /** 群状态：active 进行中 / archived 已封存（只读）。 */
    private String status;

    /** 群级权限覆盖（空=按角色默认；合法值见 Permissions）。 */
    private String permission;

    /** 群绑定的远程服务器 id（部署环节用；空=未绑定）。 */
    private Long serverId;

    private LocalDateTime createdAt;

    private LocalDateTime updatedAt;
}
