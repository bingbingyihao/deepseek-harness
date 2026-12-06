package com.deepseek.harness.business.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.conditions.Wrapper;
import com.baomidou.mybatisplus.core.metadata.TableInfoHelper;
import com.deepseek.harness.business.dao.SkillMapper;
import com.deepseek.harness.business.pojo.entity.Skill;
import com.deepseek.harness.common.BizException;
import org.apache.ibatis.builder.MapperBuilderAssistant;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

/**
 * 「列表过滤了但详情没过滤」的回归测试。
 *
 * <p>这是本次隔离最需要防的半吊子实现：界面上完全看不出来
 * （用户只会从列表点进去），但能被人拿着 id 直接读到别人的数据。
 *
 * <p>因此每个资源都要成对断言：
 *
 * <ul>
 *   <li><b>列表</b>：SQL 里真的拼了 user_id 条件（而不是查全表再在内存里滤）；</li>
 *   <li><b>详情/改/删</b>：拿别人的 id 直接访问 → <b>404</b>（不是 403）。</li>
 * </ul>
 *
 * <p>用 {@link SkillService} 作代表：它的代码结构与其他五个配置服务一致，
 * 只要它是对的，其余按同一模式写的也是对的。
 */
class SkillIsolationTest {

    private static final Long ALICE = 7L;
    private static final Long BOB = 8L;

    private SkillMapper mapper;

    private SkillService service;

    @BeforeEach
    @SuppressWarnings("unchecked")
    void setUp() {
        if (TableInfoHelper.getTableInfo(Skill.class) == null) {
            TableInfoHelper.initTableInfo(new MapperBuilderAssistant(new MybatisConfiguration(), ""), Skill.class);
        }
        mapper = mock(SkillMapper.class);
        service = new SkillService(mapper);
    }

    private Skill skill(Long id, Long ownerId) {
        Skill s = new Skill();
        s.setId(id);
        s.setUserId(ownerId);
        s.setName("技能 " + id);
        s.setInstruction("做点什么");
        s.setEnabled(1);
        return s;
    }

    // ---------------- 列表 ----------------

    /** 列表必须把 user_id 拼进 SQL，而不是查全表后在内存里过滤。 */
    @Test
    @SuppressWarnings("unchecked")
    void 列表查询带上user_id条件() {
        when(mapper.selectList(any(Wrapper.class))).thenReturn(java.util.List.of());

        service.list(ALICE);

        ArgumentCaptor<Wrapper<Skill>> captor = ArgumentCaptor.forClass(Wrapper.class);
        verify(mapper).selectList(captor.capture());
        String sql = captor.getValue().getSqlSegment().toUpperCase();
        assertTrue(sql.contains("USER_ID"), "列表查询必须带 user_id 条件，实际=" + sql);
    }

    /** 运行期注入用「我的 OR 历史全局」。 */
    @Test
    @SuppressWarnings("unchecked")
    void 注入用的查询包含历史全局行() {
        when(mapper.selectList(any(Wrapper.class))).thenReturn(java.util.List.of());

        service.listEnabled(ALICE);

        ArgumentCaptor<Wrapper<Skill>> captor = ArgumentCaptor.forClass(Wrapper.class);
        verify(mapper).selectList(captor.capture());
        String sql = captor.getValue().getSqlSegment().toUpperCase();
        assertTrue(sql.contains("IS NULL"), "运行期应带上历史全局行，实际=" + sql);
    }

    // ---------------- 详情 / 改 / 删：拿别人的 id ----------------

    @Test
    void 读别人的技能返回404() {
        when(mapper.selectById(1L)).thenReturn(skill(1L, BOB));

        BizException e = assertThrows(BizException.class, () -> service.require(1L, ALICE));
        assertEquals(404, e.getCode(), "别人的数据必须 404 —— 403 会泄漏存在性");
    }

    @Test
    void 改别人的技能返回404且不写库() {
        when(mapper.selectById(1L)).thenReturn(skill(1L, BOB));

        BizException e = assertThrows(BizException.class, () -> service.update(1L, skill(1L, ALICE), ALICE));
        assertEquals(404, e.getCode());
        verify(mapper, never()).updateById(any(Skill.class));
    }

    @Test
    void 删别人的技能返回404且不删库() {
        when(mapper.selectById(1L)).thenReturn(skill(1L, BOB));

        BizException e = assertThrows(BizException.class, () -> service.delete(1L, ALICE));
        assertEquals(404, e.getCode());
        verify(mapper, never()).deleteById(any(Long.class));
    }

    /** 自己的数据正常可读（避免「隔离做过了头，谁都读不到」）。 */
    @Test
    void 自己的技能可正常读取() {
        when(mapper.selectById(1L)).thenReturn(skill(1L, ALICE));
        assertEquals(1L, service.require(1L, ALICE).getId());
    }

    // ---------------- 创建：归属由服务端写入 ----------------

    /**
     * 创建时归属必须由服务端写入，<b>不能</b>采信请求体里的 userId。
     *
     * <p>否则任何人都能「替别人创建」，或把自己的据挂到别人名下。
     */
    @Test
    void 创建时强制写入当前用户归属() {
        Skill incoming = skill(null, BOB); // 请求体里伪造了归属
        when(mapper.insert(any(Skill.class))).thenReturn(1);

        Skill created = service.create(incoming, ALICE);

        assertEquals(ALICE, created.getUserId(), "归属必须被服务端覆盖为当前用户，而不是采信请求体");
        verify(mapper).insert(created);
    }

    /** 历史无主技能（user_id = null）对普通用户不可见。 */
    @Test
    void 历史无主技能对普通用户不可见() {
        when(mapper.selectById(1L)).thenReturn(skill(1L, null));

        BizException e = assertThrows(BizException.class, () -> service.require(1L, ALICE));
        assertEquals(404, e.getCode());
    }
}
