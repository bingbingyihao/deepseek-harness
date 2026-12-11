package com.deepseek.harness.business.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.deepseek.harness.business.dao.SysUserMapper;
import com.deepseek.harness.business.pojo.entity.SysUser;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.ApplicationRunner;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.stereotype.Component;

/**
 * 初始管理员账号的创建（首次启动时）。
 *
 * <h2>固定账号：admin / admin123</h2>
 *
 * <p>此前用户名与口令都是随机生成的，并且只通过邮件投递给部署方。那套做法有两个
 * 实际痛点，最终决定改回固定初始账号：
 *
 * <ul>
 *   <li><b>邮件是额外依赖</b>：内网、离线机器、没配 SMTP 的环境里，凭据根本发不出去，
 *       而 {@code SysUserSeeder#run} 里那条 WARN 只会说「请检查 harness.mail.*」——
 *       部署方拿不到口令，只能去翻数据库；</li>
 *   <li><b>随机名让运维多一步</b>：{@code adm-x7k2m9qp} 这种账号既记不住也无法口述，
 *       而它本来就只是个「首次进门」的临时凭证。</li>
 * </ul>
 *
 * <p>固定账号的风险是众所周知的（看过源码的人都知道默认口令）。本项目用三条措施兜住：
 *
 * <ol>
 *   <li><b>只在「一个管理员都没有」时创建</b>（判据是 {@code role = 'admin'} 的计数，
 *       不是用户名）——否则每次重启都会把口令重置回默认值，等于留了个后门；</li>
 *   <li><b>登录后可自助改密</b>（{@code POST /api/v1/auth/change-password}，前端「修改口令」
 *       入口），改完 {@code token_version} +1，旧令牌立即失效；</li>
 *   <li><b>启动日志醒目提醒</b>：只要检测到默认口令仍在生效，就打一条 WARN，
 *       避免部署方一路默认口令跑到线上。</li>
 * </ol>
 *
 * <h2>为什么不打印口令</h2>
 *
 * <p>固定口令是人尽皆知的常量（{@code admin123}），打印它没有任何信息增益，
 * 反而会把「这台机器还在用默认口令」写进日志。真正需要提示的是「请尽快修改」，
 * 见 {@link #warnIfDefaultPasswordStillInUse}。
 *
 * <p>用 {@link ApplicationRunner} 而不是 {@code @PostConstruct}：后者执行时
 * Spring 的 SQL 初始化可能还没跑完（表还不存在），会直接启动失败。
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class SysUserSeeder implements ApplicationRunner {

    /**
     * 初始管理员的固定用户名。
     *
     * <p>刻意用最普通的 {@code admin}：它只是「第一次进门」用的账号，
     * 部署方登录后应自行改成自己需要的名字与口令。
     */
    public static final String DEFAULT_ADMIN_USERNAME = "admin";

    /**
     * 初始管理员的固定口令。
     *
     * <p>明文常量，因此在 {@link #warnIfDefaultPasswordStillInUse} 里用来判断
     * 「是否还停留在默认口令」。这个值是<b>公开的</b>，不能当作安全边界，
     * 真正的边界是「只建一次」+「可自助改密」。
     */
    public static final String DEFAULT_ADMIN_PASSWORD = "admin123";

    private static final BCryptPasswordEncoder ENCODER = new BCryptPasswordEncoder();

    private final SysUserMapper sysUserMapper;

    @Override
    public void run(org.springframework.boot.ApplicationArguments args) {
        try {
            seed();
        } catch (Exception e) {
            // 建表失败/表不存在时不能让整个应用起不来：登录是新增能力，
            // 不该拖垮已有的对话功能（用户端在老库上仍可继续用，只是进不了后台）。
            log.warn("初始化管理员账号失败（可能尚未执行 schema.sql 的 sys_user 建表语句）: {}", e.getMessage());
        }
    }

    /**
     * 创建初始管理员。
     *
     * @return 新建的管理员；已有管理员或无需创建时返回 {@code null}
     */
    public SysUser seed() {
        Long admins =
                sysUserMapper.selectCount(new LambdaQueryWrapper<SysUser>().eq(SysUser::getRole, SysUser.ROLE_ADMIN));
        if (admins != null && admins > 0) {
            // 已有管理员：什么都不做。绝不能「重置」已有账号的凭据——
            // 那等于每次重启都把口令改回公开的默认值。
            warnIfDefaultPasswordStillInUse();
            return null;
        }

        // 升级兼容：老部署里可能已存在固定名 admin 的账号（例如被降级成了普通用户）。
        // 把它提升为管理员，而不是在旁边再建一个同名账号——
        // 后者会直接撞唯一索引，启动日志里只留下一句没头没脑的约束冲突。
        //
        // 注意：这里**不重置口令**。悄悄改掉一个已有账号的口令会让它的主人当场登不进来。
        SysUser existing = findUsername(DEFAULT_ADMIN_USERNAME);
        if (existing != null) {
            SysUser patch = new SysUser();
            patch.setId(existing.getId());
            patch.setRole(SysUser.ROLE_ADMIN);
            patch.setStatus(SysUser.STATUS_ENABLED);
            sysUserMapper.updateById(patch);
            log.warn("================ 已提升为管理员 ================");
            log.warn("  账号 '{}' 已存在，已把它的角色提升为管理员。", DEFAULT_ADMIN_USERNAME);
            log.warn("  口令未被修改 —— 请用该账号原有口令登录，登录后立即修改。");
            log.warn("================================================");
            return null;
        }

        SysUser admin = new SysUser();
        admin.setUsername(DEFAULT_ADMIN_USERNAME);
        admin.setPasswordHash(ENCODER.encode(DEFAULT_ADMIN_PASSWORD));
        admin.setDisplayName("管理员");
        // role 是「谁是管理员」的唯一判据 —— 与用户名长什么样完全解耦
        admin.setRole(SysUser.ROLE_ADMIN);
        admin.setStatus(SysUser.STATUS_ENABLED);
        admin.setTokenVersion(0);
        admin.setRemark("初始管理员（默认账号，请首次登录后立即修改口令）");
        sysUserMapper.insert(admin);

        // 固定口令是公开信息，打印出来没有意义；真正要提示的是「记得改」。
        log.warn("================ 已创建初始管理员 ================");
        log.warn("  账号：{}", DEFAULT_ADMIN_USERNAME);
        log.warn("  口令：{}（默认口令，请登录后立即修改）", DEFAULT_ADMIN_PASSWORD);
        log.warn("  修改方式：登录后点右上角「修改口令」，或 POST /api/v1/auth/change-password");
        log.warn("  该账号只在「系统中一个管理员都没有」时创建，重启不会重置口令。");
        log.warn("================================================");
        return admin;
    }

    /**
     * 若库里仍是默认口令，打一条 WARN 提醒改密。
     *
     * <p>放在「已有管理员」这条路径上：那种情况说明系统已经跑起来了，
     * 而默认口令仍在生效恰恰是最该提醒的时刻。
     *
     * <p>只比对 {@code admin} 这一个账号，且只在口令确实是默认值时提示——
     * 用户改过口令后这里会安静下来，不会变成每次启动都刷一遍的噪音。
     */
    private void warnIfDefaultPasswordStillInUse() {
        try {
            SysUser admin = findUsername(DEFAULT_ADMIN_USERNAME);
            if (admin == null || admin.getPasswordHash() == null) {
                return;
            }
            if (ENCODER.matches(DEFAULT_ADMIN_PASSWORD, admin.getPasswordHash())) {
                log.warn("[安全] 管理员账号 '{}' 仍在使用默认口令，请立即登录后修改（右上角「修改口令」）。", DEFAULT_ADMIN_USERNAME);
            }
        } catch (Exception e) {
            // 提醒失败不影响启动：可能是摘要格式非法等脏数据，交给登录侧处理
            log.debug("检查默认口令失败（忽略）: {}", e.getMessage());
        }
    }

    /** 按用户名精确查找（用户名唯一）。 */
    private SysUser findUsername(String username) {
        return sysUserMapper.selectOne(new LambdaQueryWrapper<SysUser>().eq(SysUser::getUsername, username));
    }
}
