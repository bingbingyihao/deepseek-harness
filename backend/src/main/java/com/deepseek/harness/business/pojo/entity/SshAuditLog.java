package com.deepseek.harness.business.pojo.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import java.time.LocalDateTime;
import lombok.Data;

/**
 * 远程命令审计日志：<b>命令执行前</b>先落库一条（exit_code 为空），执行完成后回填。
 *
 * <p>为什么必须先写：万一命令把服务器搞挂/连接断开/进程被杀，事后就没有机会补记录了；
 * 先写保证「最后一条执行到哪」永远可查。这也让「会话结束后的确定性总结」有可靠事实源——
 * 总结由代码读本表生成，而不是让模型自述做过什么（模型会漏报、美化或已被上下文截断）。
 */
@Data
@TableName("ssh_audit_log")
public class SshAuditLog {

    @TableId(type = IdType.AUTO)
    private Long id;

    private Long sessionId;

    private Long serverId;

    /** 服务器名快照：服务器配置被删/改名后仍能追溯当时操作的是哪台。 */
    private String serverName;

    /** 实际执行的命令（已做敏感信息掩码，如 -p*** / Bearer ***）。 */
    private String command;

    /** 风险等级：read / change / dangerous。 */
    private String riskLevel;

    /**
     * 执行者：agent=agent 执行并捕获输出 / manual=用户自行在终端执行（agent 无输出）/
     * denied=用户拒绝。区分它是因为「exit_code 为空」在本表有两种完全不同的含义。
     */
    private String executor;

    /** 退出码；未执行完（断线/用户手动执行/被拒）时为 null。 */
    private Integer exitCode;

    /** 输出摘要（截断后的头尾片段，非全量输出）。 */
    private String outputDigest;

    /** 用户手动执行后回填的终端输出摘要（executor=manual 时可能有）。 */
    private String manualOutput;

    private Integer durationMs;

    /** 备注（如失败原因、被拒原因、命中的禁止规则）。 */
    private String note;

    private LocalDateTime createdAt;

    private LocalDateTime finishedAt;
}
