package com.deepseek.harness.business.team;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.deepseek.harness.business.config.Permissions;
import com.deepseek.harness.business.tool.ToolRegistry;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * 角色表的一致性约束。
 *
 * <p>这些断言看着像「重复实现」，实际是防回归：角色表是整套功能的配置中枢，
 * 一个 roleKey 拼错、漏了提示词、或者把只读角色写成可写，都会在生产里表现为
 * 「某个环节产出质量莫名很差」这种极难定位的问题。
 */
class TeamRolesTest {

    /** 9 个角色一个都不能少（需求文档明确要求的角色清单）。 */
    @Test
    void 角色数量为9个() {
        // all() 只含 8 个执行角色；项目经理单独由 MANAGER_ROLE 提供，加起来才是需求里的 9 个
        assertEquals(8, TeamRoles.all().size(), "执行角色应为 8 个");
        assertEquals(9, TeamRoles.allKeys().size(), "加上项目经理共 9 个角色");
        assertTrue(TeamRoles.allKeys().contains(TeamRoles.MANAGER));
    }

    /** roleKey 唯一：重复会让「按 roleKey 找成员」出现二义性。 */
    @Test
    void roleKey唯一() {
        List<String> keys =
                TeamRoles.all().stream().map(TeamRoles.Role::roleKey).toList();
        assertEquals(keys.size(), keys.stream().distinct().count(), "roleKey 不能重复");
    }

    /** 每个角色都必须有工作要点：没有提示词的角色等于让模型自由发挥。 */
    @Test
    void 每个角色都有工作要点与职责() {
        for (TeamRoles.Role role : TeamRoles.all()) {
            assertTrue(role.prompt() != null && role.prompt().length() > 200, role.roleKey() + " 的工作要点过短");
            assertFalse(role.duty() == null || role.duty().isBlank(), role.roleKey() + " 缺少职责描述");
            assertFalse(role.displayName() == null || role.displayName().isBlank(), role.roleKey() + " 缺少展示名");
            assertNotNull(role.stage(), role.roleKey() + " 缺少所属阶段");
        }
    }

    /** 项目经理的工作要点同样不能空着：它是调度的唯一决策依据。 */
    @Test
    void 项目经理有工作要点() {
        assertTrue(TeamRoles.MANAGER_ROLE.prompt().length() > 200);
        assertTrue(TeamRoles.MANAGER_ROLE.isManager());
    }

    /**
     * 权限分配必须符合「谁该动手」的判断。
     *
     * <p>只有真正要产出文件的角色才给写权限：给收集师/分析师/验收师写权限，
     * 它们就会开始越界改代码，而这些改动没有任何环节会去验证。
     */
    @Test
    void 只有落地类角色具备写权限() {
        assertTrue(TeamRoles.canWrite(TeamRoles.CODER), "代码落地师必须能写文件");
        assertTrue(TeamRoles.canWrite(TeamRoles.TESTER), "测试师要跑测试，需要写与执行能力");
        assertTrue(TeamRoles.canWrite(TeamRoles.DEPLOYER), "部署师要执行部署命令");
        assertFalse(TeamRoles.canWrite(TeamRoles.REQUIREMENT_COLLECTOR), "需求收集师不该写代码");
        assertFalse(TeamRoles.canWrite(TeamRoles.REQUIREMENT_ANALYST), "需求分析师不该写代码");
        assertFalse(TeamRoles.canWrite(TeamRoles.DESIGN_WRITER), "设计文档输出师只出文档，不应有写权限");
        assertFalse(TeamRoles.canWrite(TeamRoles.ACCEPTOR), "验收师只判定，不改代码");
        assertFalse(TeamRoles.canWrite(TeamRoles.FEEDBACK_HANDLER), "反馈师只归类，不改代码");
    }

    /** 只读角色的默认权限必须真的是「只读」，而不是靠能力表兜底。 */
    @Test
    void 只读角色默认权限为只读() {
        assertEquals(
                Permissions.READ_ONLY,
                TeamRoles.require(TeamRoles.REQUIREMENT_COLLECTOR).defaultPermission());
        assertEquals(Permissions.ALLOW_ALL, TeamRoles.require(TeamRoles.CODER).defaultPermission());
    }

    /** 未知角色必须返回 empty：调用方据此拒绝，而不是给个默认角色偷偷干活。 */
    @Test
    void 未知角色返回空() {
        assertTrue(TeamRoles.find("not_a_role").isEmpty());
        assertTrue(TeamRoles.find(null).isEmpty());
        assertThrows(IllegalArgumentException.class, () -> TeamRoles.require("not_a_role"));
    }

    /**
     * 项目经理必须能被查到。
     *
     * <p>回归测试：这条真实出过问题——roleKey 索引建在「8 个执行角色」之上、
     * 而项目经理是单独的常量，于是 {@code find("manager")} 恒为空，
     * 表现为建群时直接报「未知角色: manager」，整群建不起来。
     */
    @Test
    void 项目经理可按roleKey查到() {
        assertTrue(TeamRoles.find(TeamRoles.MANAGER).isPresent(), "find(manager) 必须能查到项目经理");
        assertEquals("项目经理", TeamRoles.require(TeamRoles.MANAGER).displayName());
        assertFalse(TeamRoles.canWrite(TeamRoles.MANAGER), "项目经理只调度，不该有写权限");
    }

    /** 每个角色的 roleKey 都必须能反查到自己（防止再出现索引漏项）。 */
    @Test
    void 所有角色都能按roleKey反查() {
        for (String key : TeamRoles.allKeys()) {
            assertTrue(TeamRoles.find(key).isPresent(), "角色 " + key + " 无法按 roleKey 查到");
            assertEquals(key, TeamRoles.require(key).roleKey());
        }
    }

    /** 能力列表按类别给：只读角色只有 info + read。 */
    @Test
    void 只读角色能力不含写() {
        List<String> caps = TeamRoles.capabilitiesOf(TeamRoles.ACCEPTOR);
        assertTrue(caps.contains(ToolRegistry.CAP_INFO));
        assertTrue(caps.contains(ToolRegistry.CAP_READ));
        assertFalse(caps.contains(ToolRegistry.CAP_WRITE));
    }
}
