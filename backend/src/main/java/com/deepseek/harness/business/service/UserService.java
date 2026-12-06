package com.deepseek.harness.business.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.deepseek.harness.business.dao.SysUserMapper;
import com.deepseek.harness.business.pojo.entity.SysUser;
import com.deepseek.harness.common.BizException;
import java.time.LocalDateTime;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * 系统用户服务：登录校验、账号增删改查、口令重置。
 *
 * <p><b>口令处理的三条硬规则</b>（都写在这里，而不是散在 Controller）：
 * <ol>
 *   <li>入库只存 BCrypt 摘要，任何路径都不落明文；
 *   <li>任何响应都不带 {@code passwordHash}（用 VO 而不是直接回实体）；
 *   <li>登录失败不区分「账号不存在」与「口令错误」——否则等于提供一个账号枚举接口。
 * </ol>
 *
 * <p><b>为什么登录失败要统一话术</b>：返回「该用户不存在」会让攻击者用几千次请求
 * 就能把系统里有哪些账号摸清楚，再针对性地猜口令。统一成「用户名或口令错误」成本为零。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class UserService {

    /** BCrypt 强度。10 是兼顾「够慢」与「登录不吃 CPU」的常用值（单次校验约 50~100ms）。 */
    private static final int BCRYPT_STRENGTH = 10;

    /** 口令最短长度。不强制复杂度（大小写/符号）——那只会逼用户写 Password1! 这类弱口令。 */
    private static final int MIN_PASSWORD_LEN = 6;

    private static final int MAX_PASSWORD_LEN = 72; // BCrypt 只取前 72 字节，超出部分静默失效，必须显式拒绝

    /** 用户名最大长度。 */
    public static final int MAX_USERNAME_LEN = 64;

    /**
     * 用户名允许的字符集。
     *
     * <p><b>为什么抽成公开常量</b>：{@code SysUserSeeder} 会自动生成用户名，
     * 它不经过 {@link #validateUsername}，但生成的名字<b>必须</b>能通过同一套规则——
     * 否则会出现「日志给了账号，登录却说格式非法」这种极难排查的问题。
     * 把正则放在这里、让 seeder 直接复用它，是避免两份规则漂移的唯一办法。
     */
    public static final java.util.regex.Pattern USERNAME_PATTERN = java.util.regex.Pattern.compile("[A-Za-z0-9_.@-]+");

    private final SysUserMapper sysUserMapper;

    private final BCryptPasswordEncoder encoder = new BCryptPasswordEncoder(BCRYPT_STRENGTH);

    /**
     * 校验登录并返回用户（成功时顺带更新 last_login_at）。
     *
     * @throws BizException 口令错误、账号不存在或已停用时抛出（话术统一）
     */
    @Transactional
    public SysUser authenticate(String username, String rawPassword) {
        String name = username == null ? "" : username.trim();
        String password = rawPassword == null ? "" : rawPassword;
        if (name.isEmpty() || password.isEmpty()) {
            throw new BizException(400, "请输入用户名与口令");
        }
        SysUser user = findByUsername(name);
        // 账号不存在时也跑一次 BCrypt 校验（用一个固定假摘要）：
        // 否则「不存在」会明显比「口令错」返回更快，等于把账号枚举的口子又开回来。
        String hash = user == null ? "$2a$10$abcdefghijklmnopqrstuv" : user.getPasswordHash();
        boolean matched = safeMatches(password, hash);
        if (user == null || !matched) {
            throw new BizException(401, "用户名或口令错误");
        }
        if (!user.isEnabled()) {
            // 停用状态在口令校验通过后才提示：停用是管理动作，说清楚比藏起来更好用
            throw new BizException(403, "该账号已被停用，请联系管理员");
        }
        SysUser patch = new SysUser();
        patch.setId(user.getId());
        patch.setLastLoginAt(LocalDateTime.now());
        sysUserMapper.updateById(patch);
        user.setLastLoginAt(patch.getLastLoginAt());
        return user;
    }

    /** BCrypt 校验（摘要格式非法时按不匹配处理，不抛异常——脏数据不该让登录 500）。 */
    private boolean safeMatches(String raw, String hash) {
        if (hash == null || hash.isBlank()) {
            return false;
        }
        try {
            return encoder.matches(raw, hash);
        } catch (IllegalArgumentException e) {
            log.warn("用户口令摘要格式非法，按不匹配处理");
            return false;
        }
    }

    /** 按登录名查用户（大小写不敏感由库的排序列规则保证，这里直接等值查询）。 */
    public SysUser findByUsername(String username) {
        if (username == null || username.isBlank()) {
            return null;
        }
        return sysUserMapper.selectOne(new LambdaQueryWrapper<SysUser>().eq(SysUser::getUsername, username.trim()));
    }

    /** 按 id 取用户；不存在时返回 null（鉴权链路用它，不能抛异常）。 */
    public SysUser findById(Long id) {
        return id == null ? null : sysUserMapper.selectById(id);
    }

    /** 按 id 取用户，不存在时抛 401（供「当前登录用户」这类必须有人的接口使用）。 */
    public SysUser require(Long id) {
        SysUser user = findById(id);
        if (user == null) {
            throw new BizException(401, "登录状态已失效，请重新登录");
        }
        return user;
    }

    /**
     * 用户分页列表（后台）。
     *
     * @param keyword 用户名/显示名模糊匹配，可为空
     */
    public Map<String, Object> page(String keyword, long pageNo, long pageSize) {
        LambdaQueryWrapper<SysUser> wrapper = new LambdaQueryWrapper<>();
        if (keyword != null && !keyword.isBlank()) {
            String k = keyword.trim();
            wrapper.and(w -> w.like(SysUser::getUsername, k).or().like(SysUser::getDisplayName, k));
        }
        wrapper.orderByDesc(SysUser::getId);
        Page<SysUser> result = sysUserMapper.selectPage(new Page<>(Math.max(pageNo, 1), clampSize(pageSize)), wrapper);
        List<Map<String, Object>> items =
                result.getRecords().stream().map(UserService::toVO).toList();
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("items", items);
        out.put("total", result.getTotal());
        out.put("page", result.getCurrent());
        out.put("size", result.getSize());
        return out;
    }

    private static long clampSize(long size) {
        // 上限 200：后台表格一页几百行已经没人看，再大只是把数据库当导出工具用
        return Math.min(Math.max(size, 1), 200);
    }

    /** 新建用户（后台）。 */
    @Transactional
    public Map<String, Object> create(
            String username, String rawPassword, String displayName, String role, String remark) {
        String name = username == null ? "" : username.trim();
        validateUsername(name);
        validatePassword(rawPassword);
        if (findByUsername(name) != null) {
            throw new BizException(400, "用户名已存在：" + name);
        }
        SysUser user = new SysUser();
        user.setUsername(name);
        user.setPasswordHash(encoder.encode(rawPassword));
        user.setDisplayName(displayName == null || displayName.isBlank() ? null : displayName.trim());
        user.setRole(normalizeRole(role));
        user.setStatus(SysUser.STATUS_ENABLED);
        user.setRemark(remark == null || remark.isBlank() ? null : remark.trim());
        // 显式写 0：列虽有 DEFAULT 0，但依赖数据库默认值会让实体字段停在 null
        // （MyBatis 不会回填非自增列），后续拿该对象做版本比对就会出错。
        user.setTokenVersion(0);
        sysUserMapper.insert(user);
        return toVO(user);
    }

    /**
     * 修改用户（后台）。
     *
     * <p>刻意<b>不</b>在这里改口令：口令有独立的 resetPassword 接口，
     * 因为「改备注」和「改口令」的风险等级完全不同，混在一个接口里容易误操作。
     */
    @Transactional
    public Map<String, Object> update(Long id, String displayName, String role, Integer status, String remark) {
        SysUser existing = require(id);
        SysUser patch = new SysUser();
        patch.setId(existing.getId());
        if (displayName != null) {
            patch.setDisplayName(displayName.isBlank() ? null : displayName.trim());
        }
        if (role != null && !role.isBlank()) {
            patch.setRole(normalizeRole(role));
        }
        if (status != null) {
            patch.setStatus(status == SysUser.STATUS_ENABLED ? SysUser.STATUS_ENABLED : SysUser.STATUS_DISABLED);
        }
        if (remark != null) {
            patch.setRemark(remark.isBlank() ? null : remark.trim());
        }
        sysUserMapper.updateById(patch);
        return toVO(require(id));
    }

    /** 重置口令（后台）。 */
    @Transactional
    public void resetPassword(Long id, String rawPassword) {
        require(id);
        validatePassword(rawPassword);
        SysUser patch = new SysUser();
        patch.setId(id);
        patch.setPasswordHash(encoder.encode(rawPassword));
        // 版本 +1：让该用户手上所有旧令牌立即失效（强制重新登录）。
        // 管理员重置口令的典型场景是「账号疑似泄露」，此时旧令牌必须同时作废，
        // 否则改了口令而对方还能用老令牌继续操作，等于没改。
        bumpTokenVersion(id, patch);
        sysUserMapper.updateById(patch);
    }

    /** 修改自己的口令（用户自助）。需要校验旧口令，避免令牌被盗后直接改密码锁死本人。 */
    @Transactional
    public void changeOwnPassword(Long userId, String oldPassword, String newPassword) {
        SysUser user = require(userId);
        if (!safeMatches(oldPassword == null ? "" : oldPassword, user.getPasswordHash())) {
            throw new BizException(400, "原口令不正确");
        }
        validatePassword(newPassword);
        SysUser patch = new SysUser();
        patch.setId(userId);
        patch.setPasswordHash(encoder.encode(newPassword));
        // 同样 +1：改完口令后本机当前令牌也一并失效，前端会收到 401 并跳登录页。
        // 这是刻意的——「改密即重新登录」符合用户对安全动作的预期。
        bumpTokenVersion(userId, patch);
        sysUserMapper.updateById(patch);
    }

    /**
     * 把指定用户的令牌版本 +1（写入给定 patch 对象）。
     *
     * <p>用「读当前值 +1 后整列写入」而不是 SQL {@code token_version = token_version + 1}：
     * 本项目的更新都走 {@code updateById} 的单行 patch 风格。
     * 用 {@code tokenVersionOrZero()} 兜底 NULL，避免历史数据空值被写回成 NULL。
     */
    private void bumpTokenVersion(Long id, SysUser patch) {
        SysUser current = sysUserMapper.selectById(id);
        patch.setTokenVersion(current.tokenVersionOrZero() + 1);
    }

    /**
     * 删除用户（后台）。
     *
     * <p>两道保护：不能删自己（会把管理入口锁死）、不能删掉最后一个管理员
     * （否则后台再也进不去，只能改库）。
     */
    @Transactional
    public void delete(Long id, Long operatorId) {
        SysUser target = require(id);
        if (target.getId().equals(operatorId)) {
            throw new BizException(400, "不能删除当前登录的账号");
        }
        if (target.isAdmin() && countAdmins() <= 1) {
            throw new BizException(400, "这是最后一个管理员账号，不能删除");
        }
        sysUserMapper.deleteById(id);
    }

    private long countAdmins() {
        return sysUserMapper.selectCount(new LambdaQueryWrapper<SysUser>().eq(SysUser::getRole, SysUser.ROLE_ADMIN));
    }

    private static void validateUsername(String username) {
        if (username == null || username.isBlank()) {
            throw new BizException(400, "用户名不能为空");
        }
        if (username.length() > MAX_USERNAME_LEN) {
            throw new BizException(400, "用户名过长（最多 " + MAX_USERNAME_LEN + " 字符）");
        }
        // 只允许常见字符：用户名会出现在日志与后台表格里，放开特殊字符只会引入转义与伪装问题
        if (!USERNAME_PATTERN.matcher(username).matches()) {
            throw new BizException(400, "用户名只能包含字母、数字、下划线、点、@ 与短横线");
        }
    }

    private static void validatePassword(String password) {
        if (password == null || password.length() < MIN_PASSWORD_LEN) {
            throw new BizException(400, "口令至少 " + MIN_PASSWORD_LEN + " 位");
        }
        if (password.length() > MAX_PASSWORD_LEN) {
            // 必须显式拒绝：BCrypt 只取前 72 字节，超长口令的后续部分会被静默忽略，
            // 用户以为设了很长的口令，实际强度并没有增加。
            throw new BizException(400, "口令最多 " + MAX_PASSWORD_LEN + " 位");
        }
    }

    private static String normalizeRole(String role) {
        return SysUser.ROLE_ADMIN.equalsIgnoreCase(role == null ? "" : role.trim())
                ? SysUser.ROLE_ADMIN
                : SysUser.ROLE_USER;
    }

    /**
     * 转成可安全下发的 VO（<b>不含 passwordHash</b>）。
     *
     * <p>用独立的 Map 而不是直接序列化实体：这样「不小心把新加的敏感字段带到前端」
     * 不会因为给实体加了个字段就自动发生——要显式加进来才行。
     */
    public static Map<String, Object> toVO(SysUser user) {
        Map<String, Object> vo = new LinkedHashMap<>();
        vo.put("id", user.getId());
        vo.put("username", user.getUsername());
        vo.put(
                "displayName",
                user.getDisplayName() == null || user.getDisplayName().isBlank()
                        ? user.getUsername()
                        : user.getDisplayName());
        vo.put("role", user.getRole());
        vo.put("status", user.getStatus());
        vo.put("remark", user.getRemark());
        vo.put("lastLoginAt", user.getLastLoginAt());
        vo.put("createdAt", user.getCreatedAt());
        vo.put("updatedAt", user.getUpdatedAt());
        return vo;
    }
}
