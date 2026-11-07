package com.deepseek.harness.business.team;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.deepseek.harness.business.dao.TeamTaskMapper;
import com.deepseek.harness.business.pojo.entity.TeamMember;
import com.deepseek.harness.business.service.ChatStreamService;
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
 */
class TeamCoordinatorMemberStatusTest {

    private static final Long GROUP = 7L;

    private TeamGroupService groupService;
    private TeamCoordinator coordinator;

    @BeforeEach
    void setUp() {
        groupService = mock(TeamGroupService.class);
        // 其余依赖本用例用不到：失败即视为契约被改动
        coordinator = new TeamCoordinator(
                groupService,
                null,
                null,
                mock(TeamTaskMapper.class),
                null,
                null,
                mock(ChatStreamService.class),
                null,
                null,
                null);
    }

    /** 停止调度时，仍处于 working 的成员必须被复位成 idle。 */
    @Test
    void 停止调度时复位仍在干活的成员状态() {
        TeamMember working = member("backend", TeamGroupService.MEMBER_WORKING);
        when(groupService.members(GROUP)).thenReturn(List.of(working));

        coordinator.stop(GROUP);

        verify(groupService).setMemberStatus(GROUP, "backend", TeamGroupService.MEMBER_IDLE);
    }

    /** 已经是 idle/error 的成员不该被改写：上一步真实的失败结果（error）不能被抹平。 */
    @Test
    void 停止调度时不改写非working成员的状态() {
        TeamMember idle = member("backend", TeamGroupService.MEMBER_IDLE);
        TeamMember failed = member("tester", TeamGroupService.MEMBER_ERROR);
        when(groupService.members(GROUP)).thenReturn(List.of(idle, failed));

        coordinator.stop(GROUP);

        verify(groupService, never()).setMemberStatus(eq(GROUP), any(), any());
    }

    /** 状态回写失败不得让「停止」这个动作整体失败：它只是展示用信息。 */
    @Test
    void 状态回写失败不影响停止流程() {
        TeamMember working = member("backend", TeamGroupService.MEMBER_WORKING);
        when(groupService.members(GROUP)).thenReturn(List.of(working));
        org.mockito.Mockito.doThrow(new RuntimeException("db down"))
                .when(groupService)
                .setMemberStatus(GROUP, "backend", TeamGroupService.MEMBER_IDLE);

        // 不抛异常即通过；返回值表示「停止前是否在跑」，本用例没启动过调度
        assertEquals(false, coordinator.stop(GROUP));
    }

    private static TeamMember member(String roleKey, String status) {
        TeamMember member = new TeamMember();
        member.setGroupId(GROUP);
        member.setRoleKey(roleKey);
        member.setStatus(status);
        return member;
    }
}
