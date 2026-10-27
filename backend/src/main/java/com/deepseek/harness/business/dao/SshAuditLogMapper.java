package com.deepseek.harness.business.dao;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.deepseek.harness.business.pojo.entity.SshAuditLog;
import org.apache.ibatis.annotations.Mapper;

/** 远程命令审计日志 Mapper。 */
@Mapper
public interface SshAuditLogMapper extends BaseMapper<SshAuditLog> {}
