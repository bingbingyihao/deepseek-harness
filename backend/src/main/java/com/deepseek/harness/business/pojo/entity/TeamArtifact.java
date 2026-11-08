package com.deepseek.harness.business.pojo.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import java.time.LocalDateTime;
import lombok.Data;

/**
 * 交付产物实体：成员在群工作目录里产出、被登记为交付物的文件。
 *
 * <p>早期版本这里还有 {@code sharedPath}：那时每个成员有私有沙箱，产物必须靠后端
 * 复制到 {@code shared/} 才能被别人看见。现在全群共用一个工作目录，成员之间天然能看到
 * 彼此的文件，复制那一步连同这个字段一起没了——少一次磁盘读写，也少一类「复制失败」
 * 的静默问题。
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

    /** 相对群工作目录的路径。 */
    private String path;

    private Long sizeBytes;

    /** 文本正文（二进制产物为 null，仅保留文件）。 */
    private String content;

    private LocalDateTime createdAt;
}
