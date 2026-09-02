package com.deepseek.harness.business.pojo.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import java.time.LocalDateTime;
import lombok.Data;

/** 工作区实体。 */
@Data
@TableName("workspace")
public class Workspace {

    @TableId(type = IdType.AUTO)
    private Long id;

    private String name;

    /** 工作区根目录（绝对路径），文件/命令类工具的执行范围。 */
    private String path;

    private Boolean active;

    private LocalDateTime createdAt;
}
