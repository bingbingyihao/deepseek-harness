package com.deepseek.harness.business.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.conditions.Wrapper;
import com.baomidou.mybatisplus.core.metadata.TableInfoHelper;
import com.deepseek.harness.business.dao.SysUserMapper;
import com.deepseek.harness.business.pojo.entity.SysUser;
import java.util.concurrent.atomic.AtomicReference;
import org.apache.ibatis.builder.MapperBuilderAssistant;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;

/**
 * 初始管理员建号逻辑的测试。
 *
 * <h2>这个类为什么值得认真测</h2>
 *
 * <p>初始账号是<b>固定的 admin / admin123</b>，风险完全集中在「什么时候创建」上：
 *
 * <ul>
 *   <li>如果判断条件写错（比如按用户名而不是按 {@code role='admin'} 计数），
 *       就会出现<b>每次重启都重置口令</b>——用户改过的口令被悄悄改回公开值，
 *       等于系统带着一个后门在跑。人工点测时重启一次看起来「正常」，几乎发现不了；</li>
 *   <li>如果「已有 admin 账号」的升级路径顺手把口令也改了，
 *       那个账号的主人会当场登不进来。</li>
 * </ul>
 *
 * <p>因此这里重点钉住三件事：<b>只建一次</b>、<b>口令是 BCrypt 摘要</b>、
 * <b>提升路径绝不改口令</b>。
 */
class SysUserSeederTest {

    private SysUserMapper sysUserMapper;

    private SysUserSeeder seeder;

    /** 记录 insert 进来的实体，便于断言。 */
    private final AtomicReference<SysUser> inserted = new AtomicReference<>();

    private final BCryptPasswordEncoder encoder = new BCryptPasswordEncoder();

    @BeforeEach
    @SuppressWarnings("unchecked")
    void setUp() {
        // MyBatis-Plus 的 LambdaQueryWrapper 需要表元信息，否则构造 wrapper 会 NPE
        if (TableInfoHelper.getTableInfo(SysUser.class) == null) {
            TableInfoHelper.initTableInfo(new MapperBuilderAssistant(new MybatisConfiguration(), ""), SysUser.class);
        }
        sysUserMapper = mock(SysUserMapper.class);
        inserted.set(null);
        seeder = new SysUserSeeder(sysUserMapper);
    }

    /** 造一个「库里还没有任何管理员、也没有 admin 账号」的 mapper。 */
    private void givenEmptyDatabase() {
        when(sysUserMapper.selectCount(any())).thenReturn(0L);
        when(sysUserMapper.selectOne(any())).thenReturn(null);
        when(sysUserMapper.insert(any(SysUser.class))).thenAnswer(inv -> {
            SysUser u = inv.getArgument(0);
            inserted.set(u);
            return 1;
        });
    }

    // ---------------- 固定账号本身 ----------------

    /** 常量就是需求本身：admin / admin123。改动它会直接影响所有部署的默认登录方式。 */
    @Test
    void 默认账号与口令符合约定() {
        assertEquals("admin", SysUserSeeder.DEFAULT_ADMIN_USERNAME);
        assertEquals("admin123", SysUserSeeder.DEFAULT_ADMIN_PASSWORD);
    }

    /**
     * 默认口令必须能通过登录侧的校验规则（长度 ≥ 6、≤ 72）。
     *
     * <p>否则会出现「文档说用 admin123 登录，实际校验直接拒绝」这种自相矛盾的情况。
     */
    @Test
    void 默认口令满足改密校验规则() {
        String pwd = SysUserSeeder.DEFAULT_ADMIN_PASSWORD;
        assertTrue(pwd.length() >= 6 && pwd.length() <= 72, "默认口令长度必须落在合法区间: " + pwd.length());
    }

    // ---------------- 建号分支 ----------------

    /** 全新库：创建固定用户名、role=admin、启用的管理员，口令为默认口令的摘要。 */
    @Test
    void 空库时创建固定账号管理员() {
        givenEmptyDatabase();

        SysUser created = seeder.seed();

        assertNotNull(created, "空库应当创建管理员");
        SysUser saved = inserted.get();
        assertNotNull(saved);
        assertEquals("admin", saved.getUsername(), "用户名应为固定 admin");
        assertEquals(SysUser.ROLE_ADMIN, saved.getRole());
        assertEquals(SysUser.STATUS_ENABLED, saved.getStatus());
        assertEquals(0, saved.getTokenVersion());
        // 口令必须是 BCrypt 摘要，绝不能是明文
        assertTrue(saved.getPasswordHash().startsWith("$2"), "口令必须已哈希");
        assertTrue(encoder.matches("admin123", saved.getPasswordHash()), "摘要必须对应默认口令 admin123");
    }

    /** 建出来的账号必须能通过登录校验规则（否则文档里的默认账号根本登不进）。 */
    @Test
    void 默认用户名满足登录校验规则() {
        assertTrue(UserService.USERNAME_PATTERN
                .matcher(SysUserSeeder.DEFAULT_ADMIN_USERNAME)
                .matches());
    }

    /**
     * 已有管理员：必须什么都不做。
     *
     * <p>这是本类最重要的断言：一旦这里漏判，重启就会把用户改过的口令
     * 重置回公开的默认值。
     */
    @Test
    void 已有管理员时不再创建() {
        when(sysUserMapper.selectCount(any())).thenReturn(2L);

        SysUser created = seeder.seed();

        assertNull(created, "已有管理员时不该创建");
        verify(sysUserMapper, times(0)).insert(any(SysUser.class));
        // 也不能有「顺手把口令改回默认值」的动作
        verify(sysUserMapper, times(0)).updateById(any(SysUser.class));
    }

    /**
     * 第二次启动（同一个库）不创建、不重置口令。
     *
     * <p>模拟方式：第一次 seed 建了管理员后，让 selectCount 返回 1，再调一次 seed。
     * 这直接对应「重启」场景。
     */
    @Test
    void 第二次启动不重复创建也不重置口令() {
        givenEmptyDatabase();
        seeder.seed();
        verify(sysUserMapper, times(1)).insert(any(SysUser.class));

        // 重启：库里已经有一个管理员了
        when(sysUserMapper.selectCount(any())).thenReturn(1L);
        SysUser second = seeder.seed();

        assertNull(second, "重启不该再建管理员");
        verify(sysUserMapper, times(1)).insert(any(SysUser.class)); // 仍然只有第一次那一次
        verify(sysUserMapper, times(0)).updateById(any(SysUser.class)); // 也绝不能重置口令
    }

    /**
     * 用户改过口令后，重启不能把它改回去。
     *
     * <p>用一个「已被改密」的 admin 账号模拟：口令摘要不再匹配 admin123。
     * 断言 seed() 既不插入也不更新——即用户的新口令被完整保留。
     */
    @Test
    void 用户改过口令后重启不覆盖() {
        when(sysUserMapper.selectCount(any())).thenReturn(1L);
        SysUser changed = new SysUser();
        changed.setId(7L);
        changed.setUsername("admin");
        changed.setPasswordHash(encoder.encode("my-own-secret"));
        changed.setRole(SysUser.ROLE_ADMIN);
        when(sysUserMapper.selectOne(any())).thenReturn(changed);

        SysUser created = seeder.seed();

        assertNull(created);
        verify(sysUserMapper, times(0)).insert(any(SysUser.class));
        verify(sysUserMapper, times(0)).updateById(any(SysUser.class));
    }

    /**
     * 老部署里已存在固定名 admin（但被降级成普通用户）：提升为管理员，
     * 且<b>绝不改它的口令</b>——悄悄改口令会让账号主人当场登不进来。
     */
    @Test
    void 已存在admin账号时提升为管理员且不改口令() {
        when(sysUserMapper.selectCount(any())).thenReturn(0L);
        SysUser legacy = new SysUser();
        legacy.setId(9L);
        legacy.setUsername("admin");
        legacy.setPasswordHash("$2a$10$originalhash");
        legacy.setRole(SysUser.ROLE_USER);
        when(sysUserMapper.selectOne(any())).thenReturn(legacy);

        SysUser created = seeder.seed();

        assertNull(created, "提升路径不该新建账号");
        verify(sysUserMapper, times(0)).insert(any(SysUser.class));

        ArgumentCaptor<SysUser> captor = ArgumentCaptor.forClass(SysUser.class);
        verify(sysUserMapper).updateById(captor.capture());
        SysUser patch = captor.getValue();
        assertEquals(9L, patch.getId());
        assertEquals(SysUser.ROLE_ADMIN, patch.getRole(), "应提升为管理员");
        assertEquals(SysUser.STATUS_ENABLED, patch.getStatus(), "应同时启用（停用状态下提升没有意义）");
        assertNull(patch.getPasswordHash(), "绝不能改动已有账号的口令");
    }

    /** 用户名查重必须带条件（不能查全表第一条），否则任何库都会被判成「已存在」。 */
    @Test
    @SuppressWarnings("unchecked")
    void 查重是按用户名的等值查询() {
        givenEmptyDatabase();
        seeder.seed();

        ArgumentCaptor<Wrapper<SysUser>> captor = ArgumentCaptor.forClass(Wrapper.class);
        verify(sysUserMapper, org.mockito.Mockito.atLeastOnce()).selectOne(captor.capture());
        assertNotNull(captor.getValue(), "查重必须构造查询条件");
    }

    /**
     * 建号时数据库异常不能把应用拖垮。
     *
     * <p>老库可能还没执行 schema.sql（没有 sys_user 表）。此时应当只记日志、
     * 让用户端功能照常可用，而不是整个应用起不来。
     */
    @Test
    void 建表缺失时不影响启动() {
        when(sysUserMapper.selectCount(any())).thenThrow(new RuntimeException("Table 'sys_user' doesn't exist"));

        // run() 内部捕获异常，不应抛出
        seeder.run(null);

        verify(sysUserMapper, times(0)).insert(any(SysUser.class));
    }
}
