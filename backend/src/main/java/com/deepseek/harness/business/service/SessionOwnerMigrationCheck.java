package com.deepseek.harness.business.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.deepseek.harness.business.dao.SessionMapper;
import com.deepseek.harness.business.pojo.entity.ChatSession;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.ApplicationRunner;
import org.springframework.stereotype.Component;

/**
 * 启动时检查「会话归属人」这一列的迁移状态。
 *
 * <p><b>为什么需要这个检查器</b>：会话按归属人隔离之后，历史库多了一列
 * {@code chat_session.user_id}，而代码里的每条列表查询都会拼 {@code user_id = ?}。
 * 如果部署方升级后没有执行迁移语句，SQL 会直接报 {@code Unknown column 'user_id'}，
 * 表现为<b>会话列表整页 500</b>——而日志里只有一句英文 SQL 错误，很难一眼看出
 * 「原来是漏跑了一条 alter table」。
 *
 * <p>这里在启动时主动探测一次，把话说清楚：缺什么、去哪儿补、不补会怎样。
 * 与 {@link SysUserSeeder} 一样用 {@link ApplicationRunner} 而不是 {@code @PostConstruct}：
 * 后者执行时 SQL 初始化可能还没跑完。
 *
 * <p><b>只告警、不阻断启动</b>：登录与后台是新能力，不该因为它没迁移完就把
 * 整个应用拖垮——虽然此时会话列表不可用，但部署方仍能进日志看到原因。
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class SessionOwnerMigrationCheck implements ApplicationRunner {

    private final SessionMapper sessionMapper;

    @Override
    public void run(org.springframework.boot.ApplicationArguments args) {
        try {
            check();
        } catch (Exception e) {
            // 走到这里说明 user_id 列确实不存在（或表还没建），把补救办法完整说一遍
            log.error("");
            log.error("================ 会话归属人列缺失 ================");
            log.error("  升级后 chat_session 需要新增 user_id 列，否则会话列表会报错。");
            log.error("  请在数据库上执行（幂等，可重复执行）：");
            log.error("");
            log.error("    ALTER TABLE chat_session");
            log.error("        ADD COLUMN user_id BIGINT NULL");
            log.error("            COMMENT '归属人 id（sys_user.id；NULL=升级前的历史无主会话）'");
            log.error("            AFTER uuid,");
            log.error("        ADD KEY idx_user_deleted_updated (user_id, deleted_at, updated_at);");
            log.error("");
            log.error("  完整说明见 backend/doc/schema.sql 末尾的「历史库补列：会话归属人」。");
            log.error("  错误详情: {}", e.getMessage());
            log.error("================================================");
            log.error("");
        }
    }

    private void check() {
        // 能查出 null 条件的 count 就说明列存在（只需要能拼出 SQL，不关心结果）
        long orphans = sessionMapper.selectCount(new LambdaQueryWrapper<ChatSession>().isNull(ChatSession::getUserId));
        if (orphans <= 0) {
            return;
        }
        // 升级前的老会话没有归属人，对任何普通用户都不可见。
        // 不说这一句，部署方会以为「升级之后会话全丢了」。
        log.warn("");
        log.warn("================ 存在无归属人的历史会话 ================");
        log.warn("  共有 {} 条会话的 user_id 为空。", orphans);
        log.warn("  它们对任何普通用户都不可见（这是刻意的：不能把历史数据随便划给某个人）。");
        log.warn("  如需归到某个账号，请执行 backend/doc/schema.sql 末尾的认领语句，例如：");
        log.warn("");
        log.warn("    UPDATE chat_session SET user_id = (SELECT id FROM sys_user WHERE username = '你的用户名')");
        log.warn("     WHERE user_id IS NULL;");
        log.warn("");
        log.warn("  不处理也完全不影响新会话：新会话创建时会自动记在当前登录人名下。");
        log.warn("======================================================");
        log.warn("");
    }
}
