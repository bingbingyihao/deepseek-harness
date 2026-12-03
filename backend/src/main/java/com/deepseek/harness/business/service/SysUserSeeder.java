package com.deepseek.harness.business.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.deepseek.harness.business.dao.SysUserMapper;
import com.deepseek.harness.business.pojo.entity.SysUser;
import java.security.SecureRandom;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.ApplicationRunner;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.stereotype.Component;

/**
 * 初始管理员账号的创建（首次启动时）。
 *
 * <p><b>口令是启动时随机生成的，不写死在代码里</b>。
 * 之前的做法是固定 {@code admin123}，问题很明显：任何看过源码/文档的人都知道
 * 默认口令，而部署方常常忘记改——等于系统上线就带着一个公开口令。
 *
 * <p>现在每次创建都生成一个高强度随机口令，<b>只在本次启动日志里打印一次</b>：
 * <ul>
 *   <li>能读到日志的人（部署方本人）才拿得到，源码泄露不等于账号可登；
 *   <li>不落库明文、不写文件，日志是唯一出口；
 *   <li>首次登录后应立刻改掉，改完口令再重启也不会被重置（见下方「只在没有管理员时创建」）。
 * </ul>
 *
 * <p><b>只在「一个管理员都没有」时创建</b>：否则每次重启都会把管理员口令
 * 重置回某个值，等于留了一个后门。
 *
 * <p>用 {@link ApplicationRunner} 而不是 {@code @PostConstruct}：后者执行时
 * Spring 的 SQL 初始化可能还没跑完（表还不存在），会直接启动失败。
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class SysUserSeeder implements ApplicationRunner {

    /** 默认管理员登录名（口令随机生成，不用再记固定值）。 */
    private static final String DEFAULT_ADMIN = "admin";

    /**
     * 随机口令的长度。
     *
     * <p>16 位、从 62 个字符里取（大小写字母 + 数字），组合数约 62^16 ≈ 4.8e28，
     * 远超暴力破解可行范围；同时去掉容易看错的字符（0/O、1/l/I），
     * 因为用户需要照着日志手工输入一次。
     */
    private static final int PASSWORD_LENGTH = 16;

    /** 口令字符集：去掉 0 O o 1 l I，避免照抄时看错。 */
    private static final String PASSWORD_CHARS = "ABCDEFGHJKLMNPQRSTUVWXYZabcdefghijkmnpqrstuvwxyz23456789";

    private static final SecureRandom RANDOM = new SecureRandom();

    /**
     * 口令编码器。
     *
     * <p>复用同一个实例：BCryptPasswordEncoder 无状态、线程安全，
     * 而每 new 一次都会重新做内部初始化，没必要。
     */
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

    private void seed() {
        Long admins =
                sysUserMapper.selectCount(new LambdaQueryWrapper<SysUser>().eq(SysUser::getRole, SysUser.ROLE_ADMIN));
        if (admins != null && admins > 0) {
            return;
        }
        // 同名普通用户已存在时，把它提升为管理员而不是再插一条（用户名唯一，插会失败）。
        // 这种情况不生成新口令：不能悄悄改掉一个已有账号的口令。
        SysUser existing =
                sysUserMapper.selectOne(new LambdaQueryWrapper<SysUser>().eq(SysUser::getUsername, DEFAULT_ADMIN));
        if (existing != null) {
            SysUser patch = new SysUser();
            patch.setId(existing.getId());
            patch.setRole(SysUser.ROLE_ADMIN);
            patch.setStatus(SysUser.STATUS_ENABLED);
            sysUserMapper.updateById(patch);
            log.warn("================ 已提升为管理员 ================");
            log.warn("  账号 '{}' 已存在，已把它的角色提升为管理员。", DEFAULT_ADMIN);
            log.warn("  口令未被修改 —— 请用该账号原有口令登录，登录后立即修改。");
            log.warn("================================================");
            return;
        }

        String password = randomPassword();
        SysUser admin = new SysUser();
        admin.setUsername(DEFAULT_ADMIN);
        admin.setPasswordHash(ENCODER.encode(password));
        admin.setDisplayName("管理员");
        admin.setRole(SysUser.ROLE_ADMIN);
        admin.setStatus(SysUser.STATUS_ENABLED);
        admin.setTokenVersion(0);
        admin.setRemark("初始管理员（口令由系统随机生成，请首次登录后修改）");
        sysUserMapper.insert(admin);

        // 醒目打印：这是部署方唯一一次拿到该口令的机会。
        // 不改用日志文件/输出文件，是为了避免「随机口令被写进某个长期留存的文件」。
        log.warn("");
        log.warn("================ 已创建初始管理员 ================");
        log.warn("  用户名：{}", DEFAULT_ADMIN);
        log.warn("  口令  ：{}", password);
        log.warn("");
        log.warn("  该口令由系统随机生成，仅在本次启动日志中出现一次。");
        log.warn("  请立即用它与上面的用户名登录后台，并在「用户管理」里改成自己的口令。");
        log.warn("  改完之后这条日志就失效了（重启也不会重新生成，不会重置你的口令）。");
        log.warn("==================================================");
        log.warn("");
    }

    /** 生成一个易读但足够强的随机口令（去掉易混淆字符）。 */
    private static String randomPassword() {
        StringBuilder sb = new StringBuilder(PASSWORD_LENGTH);
        for (int i = 0; i < PASSWORD_LENGTH; i++) {
            sb.append(PASSWORD_CHARS.charAt(RANDOM.nextInt(PASSWORD_CHARS.length())));
        }
        return sb.toString();
    }
}
