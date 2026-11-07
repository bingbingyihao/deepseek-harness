package com.deepseek.harness.business.dao;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.deepseek.harness.business.pojo.entity.TeamMember;
import java.util.List;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Select;

@Mapper
public interface TeamMemberMapper extends BaseMapper<TeamMember> {

    /**
     * 全部「项目群角色会话」的会话 id。
     *
     * <p>用于把这些隐藏会话从普通会话列表里摘出去：它们由群自动创建，
     * 不该出现在用户的会话栏里（既不该被单独打开，也不该被单独删除）。
     *
     * <p>返回的是纯 id 列表而不是整行：调用方只需要拿去拼 {@code NOT IN}，
     * 而成员表可能有几百行（每个群 10 行），把整行读回来纯属浪费。
     */
    @Select("SELECT session_id FROM team_member WHERE session_id IS NOT NULL")
    List<Long> selectAllTeamSessionIds();

    /**
     * 全部「项目群角色沙箱」的工作区 id。
     *
     * <p>用来把这些工作区从侧栏的工作区分组里摘出去：它们是建群时自动为每个角色建的沙箱，
     * 用户不该在会话区看到它们（既不承载用户自己的会话，也不该被手动选中）。
     *
     * <p>与 {@link #selectAllTeamSessionIds} 同一思路：只取 id，不读整行。
     */
    @Select("SELECT workspace_id FROM team_member WHERE workspace_id IS NOT NULL")
    List<Long> selectAllTeamWorkspaceIds();
}
