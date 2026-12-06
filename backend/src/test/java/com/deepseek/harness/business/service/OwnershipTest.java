package com.deepseek.harness.business.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.metadata.TableInfoHelper;
import com.deepseek.harness.business.pojo.entity.Skill;
import com.deepseek.harness.common.BizException;
import org.apache.ibatis.builder.MapperBuilderAssistant;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * {@link Ownership} 的语义测试 —— 全部隔离逻辑都建立在这三条方法上。
 *
 * <p>这些方法一旦写错，影响面是「所有按用户隔离的配置」，
 * 而界面上的表现可能只是「我的配置看起来没问题」，所以必须单独钉死。
 */
class OwnershipTest {

    private static final Long ALICE = 7L;
    private static final Long BOB = 8L;

    /**
     * MyBatis-Plus 的 LambdaQueryWrapper 需要实体的表元信息，否则
     * {@code Skill::getUserId} 解析不出列名（can not find lambda cache）。
     */
    @BeforeEach
    void initTableInfo() {
        if (TableInfoHelper.getTableInfo(Skill.class) == null) {
            TableInfoHelper.initTableInfo(new MapperBuilderAssistant(new MybatisConfiguration(), ""), Skill.class);
        }
    }

    /** 用 Skill 的实体做载体（结构最简单）。 */
    private LambdaQueryWrapper<Skill> wrapper() {
        return new LambdaQueryWrapper<>();
    }

    @Test
    void mine生成等值条件() {
        LambdaQueryWrapper<Skill> w = wrapper();
        Ownership.mine(w, Skill::getUserId, ALICE);
        assertTrue(w.getSqlSegment().toUpperCase().contains("USER_ID"), "应拼出 user_id 条件");
        assertTrue(w.getParamNameValuePairs().containsValue(ALICE), "应带上 alice 的 id");
    }

    /** userId 为 null = 不过滤（内部链路语义）。 */
    @Test
    void mine在userId为null时不加条件() {
        LambdaQueryWrapper<Skill> w = wrapper();
        Ownership.mine(w, Skill::getUserId, null);
        assertTrue(w.getSqlSegment() == null || w.getSqlSegment().isBlank(), "不应产生任何条件，实际=" + w.getSqlSegment());
    }

    /** 「我能用的」必须同时包含自己的与历史全局的（IS NULL）。 */
    @Test
    void owned包含自己的与历史全局行() {
        LambdaQueryWrapper<Skill> w = wrapper();
        Ownership.owned(w, Skill::getUserId, ALICE);
        String sql = w.getSqlSegment().toUpperCase();
        assertTrue(sql.contains("USER_ID"), "应含 user_id：实际=" + sql);
        assertTrue(sql.contains("IS NULL"), "应含 IS NULL（历史全局行）：实际=" + sql);
        assertTrue(sql.contains("OR"), "应是 OR 关系：实际=" + sql);
        assertTrue(w.getParamNameValuePairs().containsValue(ALICE));
    }

    @Test
    void owned在userId为null时不加条件() {
        LambdaQueryWrapper<Skill> w = wrapper();
        Ownership.owned(w, Skill::getUserId, null);
        assertTrue(w.getSqlSegment() == null || w.getSqlSegment().isBlank());
    }

    // ---------------- 归属校验 ----------------

    @Test
    void 归属相符时通过() {
        Ownership.assertOwned(ALICE, ALICE, "不存在");
    }

    /** 别人的数据：必须是 404，不能是 403（403 会泄漏「这条存在」）。 */
    @Test
    void 归属不符时抛404而不是403() {
        BizException e = assertThrows(BizException.class, () -> Ownership.assertOwned(BOB, ALICE, "不存在"));
        assertEquals(404, e.getCode(), "必须是 404 —— 403 等于承认这条数据存在，可被用来枚举 id");
        assertTrue(e.getMessage().contains("不存在"));
    }

    /** 历史数据（user_id 为 null）：普通用户拿不到。 */
    @Test
    void 历史无主数据对普通用户不可见() {
        BizException e = assertThrows(BizException.class, () -> Ownership.assertOwned(null, ALICE, "不存在"));
        assertEquals(404, e.getCode());
    }

    /** ownerId 为 null = 不校验（内部链路）。 */
    @Test
    void 内部链路不校验归属() {
        Ownership.assertOwned(BOB, null, "不存在");
        Ownership.assertOwned(null, null, "不存在");
    }

    /** assertOwned 的文案不能泄漏「属于别人」这种信息。 */
    @Test
    void 文案不泄漏存在性() {
        BizException e = assertThrows(BizException.class, () -> Ownership.assertOwned(BOB, ALICE, "服务器不存在: 5"));
        assertTrue(e.getMessage().contains("不存在"));
        assertTrue(
                !e.getMessage().contains("别人") && !e.getMessage().contains("无权"),
                "文案不该出现「别人/无权」这类暗示，实际=" + e.getMessage());
    }
}
