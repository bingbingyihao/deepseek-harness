package com.deepseek.harness.business.dao;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.deepseek.harness.business.pojo.entity.Agent;
import org.apache.ibatis.annotations.Mapper;

/** Agent 定义表 Mapper。 */
@Mapper
public interface AgentMapper extends BaseMapper<Agent> {}
