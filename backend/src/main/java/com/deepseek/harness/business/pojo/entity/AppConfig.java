package com.deepseek.harness.business.pojo.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

/**
 * 应用配置实体（<b>每个用户一行</b>）。
 *
 * <p>{@code userId} 为 null 的行是「历史全局配置」：升级前的唯一一行，
 * 升级后只作兜底读取（{@code user_id = ? OR user_id IS NULL}），
 * 用户一旦保存过自己的配置，就只认自己那条，不再回落到它。
 */
@Data
@TableName("app_config")
public class AppConfig {

    @TableId(type = IdType.AUTO)
    private Long id;

    /** 归属用户（sys_user.id）；null = 历史全局配置。 */
    private Long userId;

    private String model;

    private String preset;

    private String permission;

    private String thinking;
}
