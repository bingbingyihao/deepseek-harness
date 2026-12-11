package com.deepseek.harness.config;

import com.deepseek.harness.business.dao.MessageColumnLimits;
import java.sql.Connection;
import java.sql.ResultSet;
import java.util.ArrayList;
import java.util.List;
import javax.sql.DataSource;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;

/**
 * 启动时报出生效的数据库类型，并在 H2 兜底模式下做一次「表是否齐全」的自检。
 *
 * <h2>为什么必须把库类型打到日志</h2>
 *
 * <p>数据库切换是一个「配错了也不会报错」的开关：
 *
 * <ul>
 *   <li>开关写成 {@code H2}、{@code " h2"}、{@code h2db} 之类时 profile 无法激活，
 *       应用会静默回落到 MySQL——而部署方以为自己切成功了；</li>
 *   <li>H2 模式下数据落在某个目录里的 {@code .mv.db} 文件，界面上完全看不出来。
 *       用户聊了半天、重启后发现「数据没了」（其实是切回了 MySQL）也无从判断。</li>
 * </ul>
 *
 * <p>启动日志是唯一能一眼核对的地方，因此这里明确打出：类型、驱动版本、脱敏后的地址。
 *
 * <h2>为什么要做表自检</h2>
 *
 * <p>{@code schema-h2.sql} 与 {@code schema.sql} 是两份独立脚本（H2 解析不了
 * MySQL 的 {@code ENGINE}/{@code COLLATE} 等子句，只能分开写）。两份必然存在漂移风险：
 * 改了 MySQL 那份却忘记同步 H2 那份，表现是「某个功能突然报列不存在」。
 *
 * <p>因此这里在 H2 模式下数一遍表，缺表时打 ERROR 并列出缺失项——
 * 让「脚本没同步」在启动时就暴露，而不是等用户点到那个功能才炸。
 */
@Slf4j
@Component
public class DbStartupReport {

    /**
     * 期望存在的表（与 schema-h2.sql 逐一对应）。
     *
     * <p>刻意在代码里再列一遍而不是解析脚本：这份清单是「事实声明」，
     * 脚本被误删/漏改时它就是对照物。新增表时两处都要加。
     */
    private static final List<String> EXPECTED_TABLES = List.of(
            "agent",
            "agent_grant",
            "agent_memory",
            "app_config",
            "chat_message",
            "chat_session",
            "mcp_server",
            "model_provider",
            "object_storage",
            "remote_policy",
            "remote_server",
            "skill",
            "ssh_audit_log",
            "sys_user",
            "team_artifact",
            "team_group",
            "team_member",
            "team_message",
            "team_task",
            "token_usage",
            "vision_config",
            "workspace");

    /**
     * 数据源用 {@link ObjectProvider} 取。
     *
     * <p>理由与 {@code MessageColumnLimits} 相同：本项目有若干只加载部分上下文的测试
     * （排除了 {@code DataSourceAutoConfiguration}）。那边用构造器强制要求 DataSource，
     * 会让这些测试直接起不来。拿不到数据源时本类退化为「只打印配置值」。
     */
    private final DataSource dataSource;

    private final String dbType;

    /**
     * 长文本列上限（可选）。
     *
     * <p>用字段注入 + {@code required = false}，而不是构造器参数：本类只保留一个
     * 构造器才能让 Spring 明确知道该用哪个；而这个依赖只是「顺手打一行日志」，
     * 缺失时不该阻断启动。
     */
    private MessageColumnLimits columnLimits;

    @Autowired
    public DbStartupReport(
            ObjectProvider<DataSource> dataSourceProvider, @Value("${harness.db.type:mysql}") String dbType) {
        this.dataSource = dataSourceProvider.getIfAvailable();
        this.dbType = dbType == null ? "mysql" : dbType.trim();
    }

    @Autowired(required = false)
    public void setColumnLimits(MessageColumnLimits columnLimits) {
        this.columnLimits = columnLimits;
    }

    /**
     * 启动完成后打印库信息。
     *
     * <p>放在 {@link ApplicationReadyEvent} 而不是 {@code @PostConstruct}：
     * 那时 SQL 初始化（建表）刚跑完，表自检才有意义；过早执行会一律报「表不存在」。
     */
    @EventListener(ApplicationReadyEvent.class)
    public void report() {
        if (dataSource == null) {
            log.warn("[数据库] 当前上下文没有数据源（库类型配置为 {}），跳过库信息检查", dbType);
            return;
        }
        try (Connection connection = dataSource.getConnection()) {
            String product = connection.getMetaData().getDatabaseProductName();
            String version = connection.getMetaData().getDatabaseProductVersion();
            String url = safeUrl(connection.getMetaData().getURL());
            if (isH2()) {
                // H2 是应急模式，必须显眼：数据不与 MySQL 互通，且只应有一个进程访问。
                log.warn("[数据库] 当前为 H2 兜底模式（harness.db.type=h2）：{} {}，地址 {}", product, version, url);
                log.warn("[数据库] H2 数据只存在本地文件中，与 MySQL 不互通；切回 MySQL 后这些数据不会随行。");
                log.warn("[数据库] H2 文件库同一时刻只允许一个进程访问，请勿同时运行桌面端与其它指向同一文件的后端。");
                checkTables(connection);
            } else {
                log.info("[数据库] 当前使用 MySQL：{} {}，地址 {}", product, version, url);
            }
            log.info("[数据库] chat_message 长文本列上限（探测结果）：{}", columnLimitsHint());
        } catch (Exception e) {
            // 连不上库时不要在这里抛异常：连接池/Spring 自己会给出更准确的原因，
            // 本类只负责「说清楚用的是哪个库」，说不了就把原因写清楚。
            log.error("[数据库] 无法读取数据库信息（库类型配置为 {}）: {}", dbType, e.getMessage());
        }
    }

    /** 数一遍表，缺表时打 ERROR 并列出缺失清单。 */
    private void checkTables(Connection connection) {
        List<String> missing = new ArrayList<>();
        for (String table : EXPECTED_TABLES) {
            if (!tableExists(connection, table)) {
                missing.add(table);
            }
        }
        if (missing.isEmpty()) {
            log.info("[数据库] H2 建表自检通过，{} 张表齐备", EXPECTED_TABLES.size());
            return;
        }
        log.error(
                "[数据库] H2 缺表 {} 张：{}。请确认 classpath:schema-h2.sql 与 doc/schema.sql 结构一致（可能是脚本未同步）",
                missing.size(),
                missing);
    }

    /**
     * 表是否存在。
     *
     * <p>用 JDBC 元数据而不是 {@code information_schema}：后者在 H2 与 MySQL 下的
     * 库名口径不同（{@code DATABASE()} 更是 MySQL 专有），元数据接口两边通用。
     *
     * <p>按忽略大小写比较：H2 里未加引号的标识符默认折成大写，而配置
     * {@code DATABASE_TO_LOWER=TRUE} 后元数据也可能报小写，两种配置下都不该误报。
     */
    private static boolean tableExists(Connection connection, String table) {
        try (ResultSet rs =
                connection.getMetaData().getTables(connection.getCatalog(), null, "%", new String[] {"TABLE"})) {
            while (rs.next()) {
                String name = rs.getString("TABLE_NAME");
                if (name != null && name.equalsIgnoreCase(table)) {
                    return true;
                }
            }
        } catch (Exception e) {
            log.debug("读取表清单失败: {}", e.getMessage());
        }
        return false;
    }

    /**
     * 顺带把长文本列的实际上限打出来。
     *
     * <p>这些上限决定「工具结果会被截断到多少」：历史上正是因为 {@code tool_calls}
     * 只有 64KB，导致整条 insert 失败、整轮对话中断。打在日志里，
     * 出问题时能立刻判断是不是容量问题。
     */
    private String columnLimitsHint() {
        if (columnLimits == null) {
            return "（未装配 MessageColumnLimits，跳过）";
        }
        return String.format(
                "content=%dB, tool_calls=%dB, stats=%dB",
                columnLimits.limitBytes(MessageColumnLimits.CONTENT),
                columnLimits.limitBytes(MessageColumnLimits.TOOL_CALLS),
                columnLimits.limitBytes(MessageColumnLimits.STATS));
    }

    /** 是否 H2 模式（大小写与空格都不敏感，与 MybatisPlusConfig 的判定保持一致）。 */
    private boolean isH2() {
        return "h2".equalsIgnoreCase(dbType);
    }

    /**
     * 把连接串里的口令类参数抹掉再打日志。
     *
     * <p>H2 内嵌库的 URL 通常不含口令，但 MySQL 的 URL 可能被加上
     * {@code ?password=...}（运维图省事时）。启动日志常被贴到工单/群里，
     * 这里统一过一遍，避免把凭据散出去。
     */
    private static String safeUrl(String url) {
        if (url == null) {
            return "(unknown)";
        }
        return url.replaceAll("(?i)(password|pwd)=[^;&]*", "$1=***");
    }
}
