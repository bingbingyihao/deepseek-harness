package com.deepseek.harness.business.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.conditions.Wrapper;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.metadata.TableInfoHelper;
import com.deepseek.harness.business.config.HarnessProperties;
import com.deepseek.harness.business.dao.TeamMemberMapper;
import com.deepseek.harness.business.dao.WorkspaceMapper;
import com.deepseek.harness.business.pojo.entity.Workspace;
import com.deepseek.harness.business.pojo.vo.WorkspaceVO;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;
import org.apache.ibatis.builder.MapperBuilderAssistant;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * 工作区列表必须排除「项目群角色沙箱」。
 *
 * <p>为什么值得单测：侧栏的会话分组是「遍历工作区列表」渲染的。项目群会给每个角色
 * 各建一个沙箱工作区，若这些沙箱留在列表里，每建一个群侧栏就多出十几个同名空分组头
 * （下面写着「暂无会话」），与「项目群」栏目里的角色会话完全重复——这正是用户反馈的问题。
 *
 * <p>会话本身的过滤已在 {@link SessionServiceTeamSessionFilterTest} 里钉住；这里管的是另一半：
 * 会话过滤掉之后，承载它们的空分组也必须一起消失。
 */
class WorkspaceServiceSandboxFilterTest {

    private WorkspaceMapper workspaceMapper;
    private TeamMemberMapper teamMemberMapper;
    private WorkspaceService service;

    @BeforeEach
    @SuppressWarnings("unchecked")
    void setUp() {
        // LambdaQueryWrapper 拼列名要用 TableInfo 缓存，单测没有 MyBatis 容器，手动初始化一次
        if (TableInfoHelper.getTableInfo(Workspace.class) == null) {
            TableInfoHelper.initTableInfo(new MapperBuilderAssistant(new MybatisConfiguration(), ""), Workspace.class);
        }
        workspaceMapper = mock(WorkspaceMapper.class);
        teamMemberMapper = mock(TeamMemberMapper.class);
        // 工作区展示名现在会按「是否落在临时目录」改写（临时会话用可读名而非 uuid），
        // 因此构造需要 TempSessionService；这里给它一个真实实例，配置为空时不会命中临时路径。
        service = new WorkspaceService(workspaceMapper, teamMemberMapper, tempSessionService());
    }

    private Workspace workspace(long id, String name) {
        Workspace w = new Workspace();
        w.setId(id);
        w.setName(name);
        w.setPath("/tmp/" + name);
        w.setCreatedAt(LocalDateTime.now());
        return w;
    }

    /** 沙箱工作区 id 必须真的进入查询条件（只查出来却不拼 NOT IN 等于没过滤）。 */
    @Test
    @SuppressWarnings("unchecked")
    void 工作区列表带上排除条件() {
        when(teamMemberMapper.selectAllTeamWorkspaceIds()).thenReturn(List.of(11L, 12L));
        AtomicReference<Wrapper<Workspace>> captured = new AtomicReference<>();
        when(workspaceMapper.selectList(any(Wrapper.class))).thenAnswer(inv -> {
            captured.set(inv.getArgument(0));
            return List.of(workspace(1L, "my-project"));
        });

        List<WorkspaceVO> items = service.list(null);

        assertEquals(1, items.size(), "用户自己的工作区应正常返回");
        assertTrue(captured.get() instanceof LambdaQueryWrapper);
        LambdaQueryWrapper<Workspace> wrapper = (LambdaQueryWrapper<Workspace>) captured.get();
        assertTrue(wrapper.getSqlSegment().contains("NOT IN"), "必须有 NOT IN: " + wrapper.getSqlSegment());
        assertTrue(wrapper.getParamNameValuePairs().containsValue(11L), "应包含被排除的沙箱工作区 id");
        assertTrue(wrapper.getParamNameValuePairs().containsValue(12L), "应包含被排除的沙箱工作区 id");
    }

    /** 没有项目群时不能拼出 NOT IN () —— 那是 SQL 语法错误。 */
    @Test
    @SuppressWarnings("unchecked")
    void 无项目群时不拼排除条件() {
        when(teamMemberMapper.selectAllTeamWorkspaceIds()).thenReturn(List.of());
        AtomicReference<Wrapper<Workspace>> captured = new AtomicReference<>();
        when(workspaceMapper.selectList(any(Wrapper.class))).thenAnswer(inv -> {
            captured.set(inv.getArgument(0));
            return List.of(workspace(1L, "ws"));
        });

        service.list(null);

        assertFalse(
                ((LambdaQueryWrapper<Workspace>) captured.get()).getSqlSegment().contains("NOT IN"));
    }

    /** 空列表（含 null）按无排除处理，不应让查询崩掉。 */
    @Test
    @SuppressWarnings("unchecked")
    void 排除列表为空时按无排除处理() {
        when(teamMemberMapper.selectAllTeamWorkspaceIds()).thenReturn(new ArrayList<>());
        when(workspaceMapper.selectList(any(Wrapper.class))).thenReturn(List.of(workspace(1L, "ws")));

        assertEquals(1, service.list(null).size());
    }

    /**
     * 测试用的 TempSessionService：真实实例 + 空的临时目录配置。
     *
     * <p>不用 mock 是为了让 {@code isTempPath} 走真实判定逻辑——它正是被测代码依赖的行为；
     * 配置留空时兜底到 {@code ~/.deepseek-harness/temp_dir}，而用例里的路径都在 /tmp 下，不会误判。
     */
    private TempSessionService tempSessionService() {
        return new TempSessionService(new HarnessProperties());
    }
}
