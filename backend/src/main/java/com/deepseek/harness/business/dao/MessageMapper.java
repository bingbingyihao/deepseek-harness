package com.deepseek.harness.business.dao;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.deepseek.harness.business.pojo.entity.ChatMessage;
import org.apache.ibatis.annotations.Mapper;

@Mapper
public interface MessageMapper extends BaseMapper<ChatMessage> {}
