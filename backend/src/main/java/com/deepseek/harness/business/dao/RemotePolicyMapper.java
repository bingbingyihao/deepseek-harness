package com.deepseek.harness.business.dao;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.deepseek.harness.business.pojo.entity.RemotePolicy;
import org.apache.ibatis.annotations.Mapper;

/** 远程命令审批策略（全局单行）的 Mapper。 */
@Mapper
public interface RemotePolicyMapper extends BaseMapper<RemotePolicy> {}
