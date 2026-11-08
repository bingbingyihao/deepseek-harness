package com.deepseek.harness.business.team;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * 角色模板库与调度约束的一致性。
 *
 * <p><b>这套断言的前提已经变了</b>：早期版本这里钉的是「群里固定有 8 个开发角色」，
 * 那正是「写论文的群里有部署师」的根源。现在角色由组长按任务点名，
 * 本类只保证「模板可用、上限有效、组长提示词存在」——真正的成员构成在运行期由数据决定。
 */
class TeamRolesTest {

    /** 组长必须能被查到，且它的提示词足够长（它是调度质量的上限）。 */
    @Test
    void 组长角色存在且有提示词() {
        assertTrue(TeamRoles.MANAGER_ROLE.isManager());
        assertEquals(TeamRoles.MANAGER, TeamRoles.MANAGER_ROLE.roleKey());
        assertTrue(TeamRoles.MANAGER_ROLE.prompt().length() > 200, "组长提示词过短，调度质量会塌");
        assertNotNull(TeamRoles.MANAGER_ROLE.displayName());
    }

    /** 组长不是「干活的人」：它不该出现在模板库（模板库是帮手的参考清单）。 */
    @Test
    void 模板库里没有组长() {
        List<String> keys =
                TeamRoles.TEMPLATES.stream().map(TeamRoles.Role::roleKey).toList();
        assertFalse(keys.contains(TeamRoles.MANAGER), "组长是固定角色，不属于可点名的模板");
    }

    /** 模板 key 唯一：重复会让「按 key 查模板」出现二义性。 */
    @Test
    void 模板key唯一() {
        List<String> keys =
                TeamRoles.TEMPLATES.stream().map(TeamRoles.Role::roleKey).toList();
        assertEquals(keys.size(), keys.stream().distinct().count(), "模板 roleKey 不能重复");
    }

    /** 每个模板都要有展示名、职责与工作要点，否则拼给组长看的建议就是半截的。 */
    @Test
    void 每个模板字段完整() {
        for (TeamRoles.Role role : TeamRoles.TEMPLATES) {
            assertTrue(role.displayName() != null && !role.displayName().isBlank(), role.roleKey() + " 缺少展示名");
            assertTrue(role.duty() != null && !role.duty().isBlank(), role.roleKey() + " 缺少职责");
            assertTrue(role.prompt() != null && !role.prompt().isBlank(), role.roleKey() + " 缺少工作要点");
            assertTrue(role.emoji() != null && !role.emoji().isBlank(), role.roleKey() + " 缺少头像");
        }
    }

    /** 模板库里不应出现「开发专用」的痕迹：这套功能要能写论文、做行程、写文档。 */
    @Test
    void 模板不绑定具体行业() {
        List<String> names =
                TeamRoles.TEMPLATES.stream().map(TeamRoles.Role::displayName).toList();
        for (String forbidden : List.of("部署", "代码", "测试", "需求收集")) {
            assertFalse(names.stream().anyMatch(n -> n.contains(forbidden)), "模板里不该出现开发专用的角色: " + forbidden);
        }
    }

    /** 模板提示词片段要覆盖全部模板（组长靠它知道有哪些常见角色可用）。 */
    @Test
    void 模板提示覆盖全部模板() {
        String hint = TeamRoles.templateHint();
        for (TeamRoles.Role role : TeamRoles.TEMPLATES) {
            assertTrue(hint.contains(role.displayName()), "提示里缺少模板 " + role.displayName());
        }
    }

    /** 按 key 查模板：命中返回，未知返回 empty（不猜一个默认角色）。 */
    @Test
    void 按key查模板() {
        assertTrue(TeamRoles.template("researcher").isPresent());
        assertTrue(TeamRoles.template("RESEARCHER").isPresent(), "查模板应忽略大小写");
        assertTrue(TeamRoles.template("not_a_role").isEmpty());
        assertTrue(TeamRoles.template(null).isEmpty());
        assertTrue(TeamRoles.template("").isEmpty());
    }

    /** 并行上限必须是正数且有硬顶：它是「单批最多同时开跑几个」的闸门。 */
    @Test
    void 并行上限有效() {
        assertTrue(TeamRoles.MAX_PARALLEL > 0);
        assertTrue(TeamRoles.MAX_PARALLEL <= 20, "单批并行不该无界增长");
    }

    /** 成员数量上限必须小而合理：用户要认得出组里有谁。 */
    @Test
    void 成员上限合理() {
        assertTrue(TeamRoles.MAX_ROLES >= 2, "至少能点两个人，否则谈不上分工");
        assertTrue(TeamRoles.MAX_ROLES <= 12, "帮手太多用户记不住，上下文也会被稀释");
    }
}
