package com.deepseek.harness.business.pojo.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

/** 技能实体（设置-Skill：启用后指令随系统提示注入对话）。 */
@Data
@TableName("skill")
public class Skill {

    @TableId(type = IdType.AUTO)
    private Long id;

    /** 技能名称。 */
    private String name;

    /** 简介。 */
    private String description;

    /** 注入给模型的指令文本。 */
    private String instruction;

    /** 是否启用（注入对话）：1 是 / 0 否。 */
    private Integer enabled;
}
