package com.deepseek.harness.business.pojo.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import java.time.LocalDateTime;
import lombok.Data;

/**
 * 交付产物实体：agent 在沙箱里产出、经后端复制到 shared/ 的文件。
 *
 * <p>为什么必须复制出沙箱：沙箱是 agent 的私有工作区（用户看不见，且随群删除会被清理），
 * 而交付物要能被后续环节的 agent 与用户读取。复制 + 登记让每份产物都能追溯到
 * 「谁在哪条任务里产出的」，同时不打破沙箱隔离。
 */
@Data
@TableName("team_artifact")
public class TeamArtifact {

    @TableId(type = IdType.AUTO)
    private Long id;

    private Long groupId;

    private Long taskId;

    private String roleKey;

    /** 文件名（展示用）。 */
    private String name;

    /** 在 agent 沙箱内的相对路径。 */
    private String path;

    /** 在群 shared/ 下的相对路径（空表示未复制成功）。 */
    private String sharedPath;

    private Long sizeBytes;

    /** 文本正文（二进制产物为 null，仅保留文件）。 */
    private String content;

    private LocalDateTime createdAt;
}
