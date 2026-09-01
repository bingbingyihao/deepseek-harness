package com.deepseek.harness.business.pojo.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

/** 应用配置实体（全局单行）。 */
@Data
@TableName("app_config")
public class AppConfig {

    @TableId(type = IdType.AUTO)
    private Long id;

    private String model;

    private String preset;

    private String permission;

    private String thinking;
}
