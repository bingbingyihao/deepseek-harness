package com.deepseek.harness.business.dao;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.deepseek.harness.business.pojo.entity.RemoteServer;
import org.apache.ibatis.annotations.Mapper;

/** 远程服务器配置 Mapper。 */
@Mapper
public interface RemoteServerMapper extends BaseMapper<RemoteServer> {}
