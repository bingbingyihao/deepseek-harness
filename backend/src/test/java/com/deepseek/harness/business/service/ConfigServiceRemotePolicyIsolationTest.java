package com.deepseek.harness.business.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.conditions.Wrapper;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.metadata.TableInfoHelper;
import com.deepseek.harness.business.config.HarnessProperties;
import com.deepseek.harness.business.config.RemotePolicies;
import com.deepseek.harness.business.dao.ConfigMapper;
import com.deepseek.harness.business.dao.ModelProviderMapper;
import com.deepseek.harness.business.dao.RemotePolicyMapper;
import com.deepseek.harness.business.pojo.entity.AppConfig;
import com.deepseek.harness.business.pojo.entity.RemotePolicy;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;
import org.apache.ibatis.builder.MapperBuilderAssistant;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * 「服务器命令执行策略」（remote_policy）的用户隔离测试。
 *
 * <h2>为什么必须钉住这一层</h2>
 *
 * <p>这条配置此前是 {@code selectList(null).get(0)} —— <b>无条件读全表、取第一行</b>。
 * 于是「谁的行被读到」完全不确定：A 用户把策略放宽成「统一允许」后，
 * B 用户的远程命令可能一起被放开，而 B 自己从没做过这个动作。
 *
 * <p>它不是普通偏好，而是「生产服务器的审批是否还需要人工确认」——
 * 跨用户放宽权限是安全问题，所以两条语义都要守住：
 * <ol>
 *   <li><b>读</b>：按 {@code user_id} 精确匹配，读不到自己的就用最严格的「逐条确认」；</li>
 *   <li><b>写</b>：写入的一定是「该用户自己那一行」，绝不改动历史全局行。</li>
 * </ol>
 *
 * <p>同时钉住「没有自己那一行时不回落到历史全局行」这条已确认的决策
 * （见 docs/design/user-isolation/02-design.md §7 决策 3）：放宽策略是强权限，不继承。
 */
class ConfigServiceRemotePolicyIsolationTest {

    /** 构造只依赖桩对象的 ConfigService；policyMapper 的行为由参数决定。 */
    @BeforeEach
    void setUp() {
        // LambdaQueryWrapper 需要 MyBatis-Plus 的实体元信息（否则 getSqlSegment 会抛
        // 「can not find lambda cache for this entity」）。这里手工初始化一次，
        // 与 SessionServiceOwnerFilterTest 的写法一致。
        if (TableInfoHelper.getTableInfo(RemotePolicy.class) == null) {
            TableInfoHelper.initTableInfo(
                    new MapperBuilderAssistant(new MybatisConfiguration(), ""), RemotePolicy.class);
        }
    }

    private ConfigService service(RemotePolicyMapper policyMapper) {
        ConfigMapper configMapper = mock(ConfigMapper.class);
        AppConfig cfg = new AppConfig();
        cfg.setModel("deepseek-v4-flash");
        cfg.setPreset("标准");
        cfg.setPermission("自动（Ask）");
        cfg.setThinking("深度思考");
        when(configMapper.selectOne(any())).thenReturn(cfg);
        when(configMapper.selectList(any())).thenReturn(List.of(cfg));
        return new ConfigService(configMapper, policyMapper, new HarnessProperties(), mock(ModelProviderMapper.class));
    }

    private RemotePolicy row(Long userId, String mode, long id) {
        RemotePolicy p = new RemotePolicy();
        p.setId(id);
        p.setUserId(userId);
        p.setMode(mode);
        return p;
    }

    @Test
    @DisplayName("读：按 user_id 精确匹配（SQL 条件里必须出现归属人）")
    @SuppressWarnings("unchecked")
    void 读取带上归属人条件() {
        RemotePolicyMapper mapper = mock(RemotePolicyMapper.class);
        AtomicReference<Wrapper<RemotePolicy>> captured = new AtomicReference<>();
        when(mapper.selectList(any())).thenAnswer(inv -> {
            captured.set(inv.getArgument(0));
            return List.of(row(7L, RemotePolicies.ALLOW_ALL, 1L));
        });

        String policy = service(mapper).remotePolicy(7L);

        assertEquals(RemotePolicies.ALLOW_ALL, policy, "应读到用户 7 自己的策略");
        // 断言「user_id = ?」真的拼进了 WHERE（只返回正确结果还不够：
        // 桩对象无论收到什么条件都会返回同一行，只断言返回值等于放过了漏拼条件的情况）
        LambdaQueryWrapper<RemotePolicy> wrapper = (LambdaQueryWrapper<RemotePolicy>) captured.get();
        String sql = wrapper.getSqlSegment();
        assertTrue(sql.contains("user_id"), "查询条件里必须有 user_id（否则隔离形同虚设）: " + sql);
        assertTrue(!sql.contains("IS NULL"), "按用户读时不该出现 IS NULL 兜底（放宽策略不继承）: " + sql);
        assertTrue(wrapper.getParamNameValuePairs().containsValue(7L), "绑定值应包含归属人 id");
    }

    @Test
    @DisplayName("读：没有自己的策略时用最严格的「逐条确认」，不回落历史全局行")
    void 没有自己的策略时不继承全局行() {
        RemotePolicyMapper mapper = mock(RemotePolicyMapper.class);
        // 库里只有一条历史全局行（user_id IS NULL）且被放宽过
        when(mapper.selectList(any())).thenAnswer(inv -> {
            LambdaQueryWrapper<RemotePolicy> wrapper = inv.getArgument(0);
            String sql = wrapper == null ? "" : wrapper.getSqlSegment();
            // 精确匹配 user_id = ? 的查询匹配不到 NULL 行 → 返回空
            if (sql.contains("IS NULL")) {
                return List.of(row(null, RemotePolicies.ALLOW_ALL, 1L));
            }
            return List.of();
        });

        assertEquals(RemotePolicies.ASK_EACH, service(mapper).remotePolicy(8L), "没有自己的策略时必须是逐条确认（放宽策略是强权限，不继承别人的设置）");
    }

    @Test
    @DisplayName("写：新策略写进「该用户自己那一行」（user_id 由服务端写入）")
    void 写入带归属人() {
        RemotePolicyMapper mapper = mock(RemotePolicyMapper.class);
        when(mapper.selectList(any())).thenReturn(List.of());
        AtomicReference<RemotePolicy> inserted = new AtomicReference<>();
        when(mapper.insert(any(RemotePolicy.class))).thenAnswer(inv -> {
            inserted.set(inv.getArgument(0));
            return 1;
        });

        service(mapper).update(permissionOnlyDto(), 9L);

        RemotePolicy saved = inserted.get();
        assertEquals(9L, saved.getUserId(), "新建行的 user_id 必须等于当前用户（不能是 null）");
        assertEquals(RemotePolicies.AUTO_READ, saved.getMode());
    }

    @Test
    @DisplayName("写：已有自己的行时更新它（不会因为库里只有历史全局行就去改全局行）")
    void 更新自己的行而不是全局行() {
        RemotePolicyMapper mapper = mock(RemotePolicyMapper.class);
        // 只有历史全局行（user_id IS NULL）
        when(mapper.selectList(any())).thenAnswer(inv -> {
            String sql = inv.getArgument(0) == null ? "" : inv.getArgument(0).toString();
            if (sql.contains("IS NULL")) {
                return List.of(row(null, RemotePolicies.ASK_EACH, 1L));
            }
            return List.of();
        });
        AtomicReference<RemotePolicy> inserted = new AtomicReference<>();
        when(mapper.insert(any(RemotePolicy.class))).thenAnswer(inv -> {
            inserted.set(inv.getArgument(0));
            return 1;
        });

        service(mapper).update(permissionOnlyDto(), 11L);

        RemotePolicy saved = inserted.get();
        assertEquals(11L, saved.getUserId(), "历史全局行是所有人的兜底数据，改它等于悄悄改掉别人的审批策略；必须为用户新建自己的行");
    }

    /** 只带 remotePolicy 的更新 DTO（避免动到 app_config 的其他列）。 */
    private com.deepseek.harness.business.pojo.dto.UpdateConfigDTO permissionOnlyDto() {
        com.deepseek.harness.business.pojo.dto.UpdateConfigDTO dto =
                new com.deepseek.harness.business.pojo.dto.UpdateConfigDTO();
        dto.setRemotePolicy(RemotePolicies.AUTO_READ);
        return dto;
    }
}
