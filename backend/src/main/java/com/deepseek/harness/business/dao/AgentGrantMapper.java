package com.deepseek.harness.business.dao;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.deepseek.harness.business.pojo.entity.AgentGrant;
import org.apache.ibatis.annotations.Mapper;

/**
 * Agent 授权表 Mapper。
 *
 * <p><b>为什么这里没有任何自定义 SQL</b>：授权是「插一行，撞唯一键就当作已经有了」，
 * 此前用 {@code INSERT IGNORE} 一步表达。但那是 MySQL 专有语法，
 * H2 兜底模式（{@code harness.db.type=h2}）下不可用。
 *
 * <p>现在改成可移植的写法：调用方用继承来的 {@link #insert} 正常插入，
 * 撞唯一键时捕获 {@code DuplicateKeyException} —— 语义与 {@code INSERT IGNORE} 等价
 * （已存在则视作成功），但不依赖任何一方的专有话法。见 {@code AgentAccessService#grant}。
 *
 * <p>{@code created_at} 不在这里赋值：实体里留 null，MyBatis-Plus 默认的
 * {@code NOT_NULL} 策略会把它从 INSERT 列表里排除，由建表语句的
 * {@code DEFAULT CURRENT_TIMESTAMP} 兜底。两个库都支持这个默认值。
 */
@Mapper
public interface AgentGrantMapper extends BaseMapper<AgentGrant> {}
