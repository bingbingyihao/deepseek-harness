package com.deepseek.harness.business.team;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.deepseek.harness.business.dao.TeamTaskMapper;
import com.deepseek.harness.business.pojo.entity.TeamMember;
import com.deepseek.harness.business.service.ChatStreamService;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * 成员运行状态必须「落库」而不只是「推事件」。
 *
 * <p>为什么值得单测：这个状态有两个消费者——群页面走 SSE 推送、侧栏走群列表接口读库。
 * 早期实现只在前端内存里改状态，于是侧栏的「谁正在干活」只有刷新整页才对得上，
 * 表现为用户说的「进度推进了但左边不动」。这条约束很容易在后续重构中被无意破坏
 * （少写一次 setMemberStatus 界面上并不会报错），所以在这里钉住。
 *
 * <p>并行改造后这条约束更要紧：一批可能有多个人同时为 working，
 * 停止时<b>每一个</b>都得复位，否则侧栏会同时挂着好几个永不熄灭的绿点。
 */
class TeamCoordinatorMemberStatusTest {

    private static final Long GROUP = 7L;

    private TeamGroupService groupService;
    private ChatStreamService chatStreamService;
    private TeamCoordinator coordinator;

    @BeforeEach
    void setUp() {
        groupService = mock(TeamGroupService.class);
        chatStreamService = mock(ChatStreamService.class);
        // 其余依赖本用例用不到：失败即视为契约被改动
        coordinator = new TeamCoordinator(
                groupService,
                null,
                null,
                mock(TeamTaskMapper.class),
                null,
                null,
                chatStreamService,
                null,
                null,
                new ObjectMapper());
    }

    /** 停止调度时，仍处于 working 的成员必须被复位成 idle。 */
    @Test
    void 停止调度时复位仍在干活的成员状态() {
        TeamMember working = member("r1", TeamGroupService.MEMBER_WORKING);
        when(groupService.members(GROUP)).thenReturn(List.of(working));

        coordinator.stop(GROUP);

        verify(groupService).setMemberStatus(GROUP, "r1", TeamGroupService.MEMBER_IDLE);
    }

    /** 一批有多个人在干活时，每一个都要被复位（不能只复位第一个）。 */
    @Test
    void 并行的多个成员全部复位() {
        TeamMember a = member("r1", TeamGroupService.MEMBER_WORKING);
        TeamMember b = member("r2", TeamGroupService.MEMBER_WORKING);
        TeamMember c = member("r3", TeamGroupService.MEMBER_WORKING);
        when(groupService.members(GROUP)).thenReturn(List.of(a, b, c));

        coordinator.stop(GROUP);

        verify(groupService).setMemberStatus(GROUP, "r1", TeamGroupService.MEMBER_IDLE);
        verify(groupService).setMemberStatus(GROUP, "r2", TeamGroupService.MEMBER_IDLE);
        verify(groupService).setMemberStatus(GROUP, "r3", TeamGroupService.MEMBER_IDLE);
    }

    /** 已经是 idle/error 的成员不该被改写：上一步真实的失败结果（error）不能被抹平。 */
    @Test
    void 停止调度时不改写非working成员的状态() {
        TeamMember idle = member("r1", TeamGroupService.MEMBER_IDLE);
        TeamMember failed = member("r2", TeamGroupService.MEMBER_ERROR);
        when(groupService.members(GROUP)).thenReturn(List.of(idle, failed));

        coordinator.stop(GROUP);

        verify(groupService, never()).setMemberStatus(eq(GROUP), any(), any());
    }

    /** 状态回写失败不得让「停止」这个动作整体失败：它只是展示用信息。 */
    @Test
    void 状态回写失败不影响停止流程() {
        TeamMember working = member("r1", TeamGroupService.MEMBER_WORKING);
        when(groupService.members(GROUP)).thenReturn(List.of(working));
        org.mockito.Mockito.doThrow(new RuntimeException("db down"))
                .when(groupService)
                .setMemberStatus(GROUP, "r1", TeamGroupService.MEMBER_IDLE);

        // 不抛异常即通过；返回值表示「停止前是否在跑」，本用例没启动过调度
        assertFalse(coordinator.stop(GROUP));
    }

    /** 停止时要把正在干活的成员会话都取消掉（否则后台还在烧 token）。 */
    @Test
    void 停止时取消全部在跑的会话() {
        TeamMember a = member("r1", TeamGroupService.MEMBER_WORKING);
        a.setSessionId(101L);
        TeamMember b = member("r2", TeamGroupService.MEMBER_WORKING);
        b.setSessionId(102L);
        when(groupService.members(GROUP)).thenReturn(List.of(a, b));

        coordinator.stop(GROUP);

        verify(chatStreamService).cancel(101L);
        verify(chatStreamService).cancel(102L);
    }

    /** 组长的会话不该被取消：它只做决策调用，不参与长时间干活。 */
    @Test
    void 停止时不取消组长会话() {
        TeamMember manager = member(TeamRoles.MANAGER, TeamGroupService.MEMBER_IDLE);
        manager.setRoleKind(TeamMember.KIND_MANAGER);
        manager.setSessionId(201L);
        when(groupService.members(GROUP)).thenReturn(List.of(manager));

        coordinator.stop(GROUP);

        verify(chatStreamService, never()).cancel(201L);
    }

    /** 该群是否在跑：初始为否，且 stop 之后仍为否（不残留运行标记）。 */
    @Test
    void 运行标记可查询且可清除() {
        when(groupService.members(GROUP)).thenReturn(List.of());
        assertFalse(coordinator.isRunning(GROUP));
        coordinator.stop(GROUP);
        assertFalse(coordinator.isRunning(GROUP));
    }

    private static TeamMember member(String roleKey, String status) {
        TeamMember member = new TeamMember();
        member.setGroupId(GROUP);
        member.setRoleKey(roleKey);
        member.setRoleKind(TeamMember.KIND_WORKER);
        member.setStatus(status);
        return member;
    }
}
