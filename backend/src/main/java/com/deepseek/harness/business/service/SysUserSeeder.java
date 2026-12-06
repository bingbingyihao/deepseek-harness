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
 * <h2>用户名与口令都是随机的</h2>
 *
 * <p>此前的做法是固定 {@code admin / admin123}，问题很明显：任何看过源码/文档的人
 * 都知道默认凭据，而部署方常常忘记改——等于系统上线就带着一个公开口令。
 *
 * <p>之后口令改成了随机生成，但<b>用户名仍固定 {@code admin}</b>。那仍然留下一个缺口：
 * 登录接口必然要有用户名参数，而 {@code admin} 是每个系统的默认名，
 * 攻击者拿到域名后可以直接打 {@code {"username":"admin", ...}} ——
 * <b>只需要爆破一维</b>。限流（见 {@code rate/RateLimitRules}）虽然把成功率压得很低，
 * 但把攻击面从二维压到一维本身就是不该留的便宜。
 *
 * <p>现在两者都随机，且<b>只在本次启动日志里打印一次</b>：
 *
 * <ul>
 *   <li>能读到日志的人（部署方本人）才拿得到，源码泄露不等于账号可登；
 *   <li>不落库明文、不写文件，日志是唯一出口；
 *   <li>首次登录后应立刻改掉，改完再重启也不会被重置（见下）。
 * </ul>
 *
 * <h2>只在「一个管理员都没有」时创建</h2>
 *
 * <p>否则每次重启都会把管理员凭据重置回某个已知值，等于留了一个后门。
 *
 * <p><b>判断依据是 {@code role = 'admin'} 的计数，不是用户名。</b>
 * 这一点在用户名随机化之后尤其关键：若改成「库里有没有叫 admin 的用户」，
 * 随机用户名会让这个条件永远为假，每次重启都会新建一个管理员。
 *
 * <p>用 {@link ApplicationRunner} 而不是 {@code @PostConstruct}：后者执行时
 * Spring 的 SQL 初始化可能还没跑完（表还不存在），会直接启动失败。
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class SysUserSeeder implements ApplicationRunner {

    /**
     * 随机用户名的前缀。
     *
     * <p>带一个可辨识的前缀，是为了让运维在用户列表里一眼认出「这是系统生成的管理员」——
     * 纯随机串在列表里毫无辨识度，出问题时很难判断哪些是初始账号。
     */
    static final String USERNAME_PREFIX = "adm-";

    /**
     * 用户名后缀长度。
     *
     * <p>8 位、32 个字符（小写字母去掉 l/o + 数字去掉 0/1），组合数约 1.1e12，
     * 足够不可猜测；同时因为全小写且无易混淆字符，照抄日志时不容易输错。
     */
    static final int USERNAME_SUFFIX_LEN = 8;

    /** 用户名后缀字符集：去掉 0 o 1 l，避免照抄时看错。 */
    private static final String USERNAME_CHARS = "abcdefghijkmnpqrstuvwxyz23456789";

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

    /** 用户名冲突时的重试次数（撞车概率极低，连续失败说明该人工介入）。 */
    private static final int USERNAME_MAX_ATTEMPTS = 5;

    /**
     * 本分支之前的固定管理员登录名。
     *
     * <p><b>只用于「升级兼容」判断，不再作为新建账号的名字</b>：
     * 老部署里若已存在这个账号，应把它提升为管理员，而不是在它旁边再建一个随机名管理员
     * （否则会出现两个管理员，部署方不知道该用哪个）。
     */
    private static final String LEGACY_DEFAULT_ADMIN = "admin";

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
            // 那等于每次重启都留一个已知口令的后门。
            return null;
        }

        // 升级兼容：老部署里可能已存在固定名 admin 的账号（普通用户或管理员被降级过）。
        // 把它提升为管理员，而不是在旁边再建一个随机名管理员。
        // 注意这里不生成新口令：不能悄悄改掉一个已有账号的口令。
        SysUser legacy = findUsername(LEGACY_DEFAULT_ADMIN);
        if (legacy != null) {
            SysUser patch = new SysUser();
            patch.setId(legacy.getId());
            patch.setRole(SysUser.ROLE_ADMIN);
            patch.setStatus(SysUser.STATUS_ENABLED);
            sysUserMapper.updateById(patch);
            log.warn("================ 已提升为管理员 ================");
            log.warn("  账号 '{}' 已存在，已把它的角色提升为管理员。", LEGACY_DEFAULT_ADMIN);
            log.warn("  口令未被修改 —— 请用该账号原有口令登录，登录后立即修改。");
            log.warn("================================================");
            return null;
        }

        String username = generateUniqueUsername();
        String password = randomPassword();

        SysUser admin = new SysUser();
        admin.setUsername(username);
        admin.setPasswordHash(ENCODER.encode(password));
        admin.setDisplayName("管理员");
        // role 是「谁是管理员」的唯一判据 —— 与用户名长什么样完全解耦
        admin.setRole(SysUser.ROLE_ADMIN);
        admin.setStatus(SysUser.STATUS_ENABLED);
        admin.setTokenVersion(0);
        admin.setRemark("初始管理员（用户名与口令均由系统随机生成，请首次登录后修改）");
        sysUserMapper.insert(admin);

        // 醒目打印：这是部署方唯一一次拿到凭据的机会。
        // 不改用日志文件/输出文件，是为了避免「随机凭据被写进某个长期留存的文件」。
        log.warn("");
        log.warn("================ 已创建初始管理员 ================");
        log.warn("  用户名：{}", username);
        log.warn("  口令  ：{}", password);
        log.warn("");
        log.warn("  二者均由系统随机生成，仅在本启动日志中出现一次 —— 请立刻保存这段日志。");
        log.warn("  用户名不再是固定的 admin；丢失后只能直连数据库修改（见 docs/auth-and-admin.md）。");
        log.warn("  登录后请在「用户管理」里改成自己记得的用户名与口令。");
        log.warn("  改完之后这条日志即失效（重启不会重新生成，也不会重置你的凭据）。");
        log.warn("==================================================");
        log.warn("");
        return admin;
    }

    /**
     * 生成一个「不与库中已有用户名冲突」的随机用户名。
     *
     * <p>理论上撞车概率极低，但唯一索引会让插入直接失败，所以这里主动重试。
     * 连续失败说明用户表里已有大量 {@code adm-} 开头的账号，人工介入比继续重试更合适。
     */
    private String generateUniqueUsername() {
        for (int attempt = 1; attempt <= USERNAME_MAX_ATTEMPTS; attempt++) {
            String candidate = randomUsername();
            if (findUsername(candidate) == null) {
                return candidate;
            }
            log.warn("随机生成的初始管理员用户名 {} 已存在，重试第 {} 次", candidate, attempt);
        }
        throw new IllegalStateException("连续 " + USERNAME_MAX_ATTEMPTS + " 次生成的随机用户名都已存在，请人工创建管理员账号");
    }

    /**
     * 生成随机用户名：{@code adm-} + 8 位后缀。
     *
     * <p>生成后<b>主动用与 {@code UserService} 相同的规则自检</b>。
     * 这一步不能省：seeder 不经过 {@code UserService.validateUsername}，
     * 一旦字符集写错，结果是「日志给了账号，登录却提示用户名非法」——极难排查。
     */
    static String randomUsername() {
        StringBuilder suffix = new StringBuilder(USERNAME_SUFFIX_LEN);
        for (int i = 0; i < USERNAME_SUFFIX_LEN; i++) {
            suffix.append(USERNAME_CHARS.charAt(RANDOM.nextInt(USERNAME_CHARS.length())));
        }
        String name = USERNAME_PREFIX + suffix;
        // 与 UserService#validateUsername 同一套规则（共用常量，避免两份规则漂移）
        if (name.length() > UserService.MAX_USERNAME_LEN
                || !UserService.USERNAME_PATTERN.matcher(name).matches()) {
            throw new IllegalStateException("生成的用户名不满足登录校验规则: " + name);
        }
        return name;
    }

    /** 生成一个易读但足够强的随机口令（去掉易混淆字符）。 */
    static String randomPassword() {
        StringBuilder sb = new StringBuilder(PASSWORD_LENGTH);
        for (int i = 0; i < PASSWORD_LENGTH; i++) {
            sb.append(PASSWORD_CHARS.charAt(RANDOM.nextInt(PASSWORD_CHARS.length())));
        }
        return sb.toString();
    }

    /** 按用户名精确查找（用户名唯一）。 */
    private SysUser findUsername(String username) {
        return sysUserMapper.selectOne(new LambdaQueryWrapper<SysUser>().eq(SysUser::getUsername, username));
    }
}
