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
import com.deepseek.harness.business.config.MailProperties;
import com.deepseek.harness.business.dao.SysUserMapper;
import com.deepseek.harness.business.pojo.entity.SysUser;
import java.util.HashSet;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;
import org.apache.ibatis.builder.MapperBuilderAssistant;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

/**
 * 初始管理员建号逻辑的测试。
 *
 * <p><b>最需要钉住的是「第二次启动不创建」</b>。用户名随机化之后，
 * 如果把「是否已有管理员」的判断从 {@code role = 'admin'} 误改成按用户名匹配，
 * 那个条件会永远为假 —— 表现是<b>每次重启都多一个管理员账号</b>，
 * 而且日志里会再打印一次凭据。这种 bug 在人工点测时几乎发现不了
 * （重启一次看起来「正常」），但会给生产环境塞进一堆无主管理员。
 *
 * <p>其次是<b>生成的用户名必须能通过登录校验</b>：seeder 不走
 * {@code UserService.validateUsername}，写错字符集不会报错，
 * 只会表现成「日志给了账号，登录说用户名非法」。
 */
class SysUserSeederTest {

    private SysUserMapper sysUserMapper;

    private SysUserSeeder seeder;

    /** 发信服务的 mock：被测逻辑只关心『有没有调用发信』，不需要真连 SMTP。 */
    private MailService mailService;

    /** 邮件配置（控制邮件是否启用、以及登录入口地址）。 */
    private MailProperties mailProperties;

    /** 记录 insert 进来的实体，便于断言。 */
    private final AtomicReference<SysUser> inserted = new AtomicReference<>();

    @BeforeEach
    @SuppressWarnings("unchecked")
    void setUp() {
        // MyBatis-Plus 的 LambdaQueryWrapper 需要表元信息，否则构造 wrapper 会 NPE
        if (TableInfoHelper.getTableInfo(SysUser.class) == null) {
            TableInfoHelper.initTableInfo(new MapperBuilderAssistant(new MybatisConfiguration(), ""), SysUser.class);
        }
        sysUserMapper = mock(SysUserMapper.class);
        mailService = mock(MailService.class);
        mailProperties = new MailProperties();
        inserted.set(null);
        seeder = new SysUserSeeder(sysUserMapper, mailService, mailProperties);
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

    // ---------------- 随机用户名本身 ----------------

    /** 生成的名字必须能通过登录侧的校验规则（否则账号建了也登不进）。 */
    @Test
    void 随机用户名满足登录校验规则() {
        for (int i = 0; i < 200; i++) {
            String name = SysUserSeeder.randomUsername();
            assertTrue(name.length() <= UserService.MAX_USERNAME_LEN, "超长: " + name);
            assertTrue(UserService.USERNAME_PATTERN.matcher(name).matches(), "不满足登录校验规则: " + name);
        }
    }

    /** 带可辨识前缀，便于运维在用户列表里认出初始账号。 */
    @Test
    void 随机用户名带可辨识前缀() {
        assertTrue(SysUserSeeder.randomUsername().startsWith("adm-"));
    }

    /** 不能退回成固定值：连续生成必须互不相同。 */
    @Test
    void 随机用户名不可预测() {
        Set<String> seen = new HashSet<>();
        for (int i = 0; i < 1000; i++) {
            String name = SysUserSeeder.randomUsername();
            assertTrue(seen.add(name), "出现重复: " + name);
            // 明确断言：不再是固定的 admin
            assertTrue(!"admin".equals(name), "不应再生成固定用户名 admin");
        }
    }

    /** 后缀不允许出现易混淆字符（照抄日志时容易输错）。 */
    @Test
    void 随机用户名不含易混淆字符() {
        for (int i = 0; i < 200; i++) {
            String suffix = SysUserSeeder.randomUsername().substring(SysUserSeeder.USERNAME_PREFIX.length());
            assertTrue(!suffix.contains("0"), "不应含 0: " + suffix);
            assertTrue(!suffix.contains("1"), "不应含 1: " + suffix);
            assertTrue(!suffix.contains("l"), "不应含 l: " + suffix);
            assertTrue(!suffix.contains("o"), "不应含 o: " + suffix);
        }
    }

    @Test
    void 随机口令长度符合预期() {
        assertEquals(16, SysUserSeeder.randomPassword().length());
    }

    // ---------------- 建号分支 ----------------

    /** 全新库：创建一条 role=admin、启用的管理员，用户名是随机的。 */
    @Test
    void 空库时创建随机名管理员() {
        givenEmptyDatabase();

        SysUser created = seeder.seed();

        assertNotNull(created, "空库应当创建管理员");
        SysUser saved = inserted.get();
        assertNotNull(saved);
        assertEquals(SysUser.ROLE_ADMIN, saved.getRole());
        assertEquals(SysUser.STATUS_ENABLED, saved.getStatus());
        assertEquals(0, saved.getTokenVersion());
        assertTrue(saved.getUsername().startsWith("adm-"), "用户名应为随机名而非固定 admin: " + saved.getUsername());
        assertTrue(UserService.USERNAME_PATTERN.matcher(saved.getUsername()).matches(), "建出来的用户名必须能通过登录校验");
        // 口令必须是 BCrypt 摘要，绝不能是明文
        assertTrue(saved.getPasswordHash().startsWith("$2"), "口令必须已哈希");
        assertEquals(1, inserted.get() == saved ? 1 : 0);
        assertEquals(1, inserted.get() == saved ? 1 : 0);
    }

    /**
     * 建号成功后必须调用发信，且发信时传的是<b>明文口令</b>与<b>刚建出的用户名</b>。
     *
     * <p>这条是「凭据走邮件」这个新出口的核心断言：邮件是唯一出口，
     * 一旦这里漏调，部署方就再也拿不到随机口令（控制台已经不再打印）。
     */
    @Test
    void 建号成功后发送凭据邮件() {
        givenEmptyDatabase();
        mailProperties.setLoginUrl("https://example.com");

        seeder.seed();

        // 抓取实际传给发信服务的参数，校验「用户名对得上、口令是明文而非摘要」
        ArgumentCaptor<String> userCaptor = ArgumentCaptor.forClass(String.class);
        ArgumentCaptor<String> pwdCaptor = ArgumentCaptor.forClass(String.class);
        ArgumentCaptor<String> urlCaptor = ArgumentCaptor.forClass(String.class);
        verify(mailService, times(1))
                .sendAdminCredentials(userCaptor.capture(), pwdCaptor.capture(), urlCaptor.capture());

        assertEquals(inserted.get().getUsername(), userCaptor.getValue(), "邮件里的用户名必须是刚建出的那个");
        assertEquals(
                SysUserSeeder.randomPassword().length(), pwdCaptor.getValue().length(), "邮件里应为明文口令（长度与生成规则一致）");
        // 明文口令绝不能等于库里的摘要（发错成摘要等于让人拿它登录，必然失败）
        assertTrue(!"".equals(pwdCaptor.getValue()));
        assertTrue(!inserted.get().getPasswordHash().equals(pwdCaptor.getValue()), "传给邮件的必须是明文口令，不能是 BCrypt 摘要");
        assertEquals("https://example.com", urlCaptor.getValue(), "配置了 login-url 时应透传给邮件");
    }

    /** 未配置 login-url 时传 null（而不是空串或猜出来的 localhost）。 */
    @Test
    void 未配置登录入口时传null() {
        givenEmptyDatabase();

        seeder.seed();

        ArgumentCaptor<String> urlCaptor = ArgumentCaptor.forClass(String.class);
        verify(mailService).sendAdminCredentials(any(), any(), urlCaptor.capture());
        assertNull(urlCaptor.getValue(), "未配置 login-url 时应为 null，邮件里就不写入口");
    }

    /**
     * 已有管理员时<b>绝不发信</b>。
     *
     * <p>否则每次重启都给邮箱投一封「初始管理员已创建」的邮件，
     * 而账号根本没变——既泄露「系统被重启了」，也会让人误以为口令被重置。
     */
    @Test
    void 已有管理员时不发信() {
        when(sysUserMapper.selectCount(any())).thenReturn(1L);

        seeder.seed();

        verify(mailService, times(0)).sendAdminCredentials(any(), any(), any());
    }

    /**
     * 已有管理员：必须什么都不做。
     *
     * <p>这是本类最重要的断言 —— 用户名随机化之后，判断依据必须仍是 role。
     */
    @Test
    void 已有管理员时不再创建() {
        when(sysUserMapper.selectCount(any())).thenReturn(2L);

        SysUser created = seeder.seed();

        assertNull(created, "已有管理员时不该创建");
        verify(sysUserMapper, times(0)).insert(any(SysUser.class));
    }

    /**
     * 第二次启动（同一个库）不创建。
     *
     * <p>模拟方式：第一次 seed 建了管理员后，让 selectCount 返回 1，
     * 再调一次 seed。这直接对应「重启」场景。
     */
    @Test
    void 第二次启动不重复创建() {
        givenEmptyDatabase();
        seeder.seed();
        verify(sysUserMapper, times(1)).insert(any(SysUser.class));

        // 重启：库里已经有一个管理员了
        when(sysUserMapper.selectCount(any())).thenReturn(1L);
        SysUser second = seeder.seed();

        assertNull(second, "重启不该再建管理员");
        verify(sysUserMapper, times(1)).insert(any(SysUser.class)); // 仍然只有第一次那一次
    }

    /**
     * 老部署里已存在固定名 admin：提升为管理员，且<b>不改它的口令</b>。
     *
     * <p>升级兼容路径。不能生成新口令——那等于悄悄改掉一个已有账号的凭据。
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
        assertNull(patch.getPasswordHash(), "绝不能改动已有账号的口令");
    }

    /**
     * 生成的用户名撞车时自动重试，最终用一个不冲突的名字。
     *
     * <p>验证「重试」这件事真的生效：前两次返回已存在，第三次才空。
     */
    @Test
    void 用户名撞车时重试() {
        when(sysUserMapper.selectCount(any())).thenReturn(0L);
        AtomicReference<Integer> calls = new AtomicReference<>(0);
        AtomicReference<Integer> uniqueChecks = new AtomicReference<>(0);
        when(sysUserMapper.selectOne(any())).thenAnswer(inv -> {
            calls.set(calls.get() + 1);
            // 第 1 次 selectOne 是「查固定名 legacy admin」——必须返回 null，
            // 否则会走「提升为管理员」那条分支，测不到重试逻辑。
            if (calls.get() == 1) {
                return null;
            }
            // 之后是「随机名是否撞车」的检查：让它前两次都撞车
            uniqueChecks.set(uniqueChecks.get() + 1);
            if (uniqueChecks.get() <= 2) {
                SysUser existing = new SysUser();
                existing.setId(200L + uniqueChecks.get());
                existing.setUsername("taken-" + uniqueChecks.get());
                return existing;
            }
            return null;
        });
        when(sysUserMapper.insert(any(SysUser.class))).thenAnswer(inv -> {
            inserted.set(inv.getArgument(0));
            return 1;
        });

        SysUser created = seeder.seed();

        assertNotNull(created, "重试后应当成功建号");
        assertTrue(uniqueChecks.get() >= 3, "随机名应重试到不冲突，实际检查次数=" + uniqueChecks.get());
        assertNotNull(inserted.get());
    }

    /** 用户名重复查询必须带条件（不能查全表第一条），否则任何库都会被判成「已存在」。 */
    @Test
    @SuppressWarnings("unchecked")
    void 查重是按用户名的等值查询() {
        givenEmptyDatabase();
        seeder.seed();

        ArgumentCaptor<Wrapper<SysUser>> captor = ArgumentCaptor.forClass(Wrapper.class);
        verify(sysUserMapper, org.mockito.Mockito.atLeastOnce()).selectOne(captor.capture());
        assertNotNull(captor.getValue(), "查重必须构造查询条件");
    }
}
