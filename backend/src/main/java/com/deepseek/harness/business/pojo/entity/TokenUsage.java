package com.deepseek.harness.business.pojo.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import java.time.LocalDateTime;
import lombok.Data;

/**
 * 单次模型调用的 token 消耗记录（后台「token 消耗记录」的数据源）。
 *
 * <p><b>为什么一次模型调用一行</b>：一条 assistant 消息背后可能是几十轮工具调用，
 * 每轮都独立计费。只有按轮存，才能算清「这条消息花了多少」，也才能在后台看到调用次数。
 *
 * <p><b>为什么不复用 {@code chat_message.stats}</b>：那里存的是给人看的展示串
 * （"12.3k"、"1.8s"），token 数已被格式化，做汇总等于把展示层当数据层用；
 * 且它是 MEDIUMTEXT，建不了索引、按时间聚合要全表扫。这里存原始整数。
 *
 * <p><b>为什么存 username / sessionUuid 快照</b>：用户改名、会话被彻底删除之后，
 * 后台的历史消耗记录仍然要能追溯「这是谁、哪个会话花的」，所以冗余一份快照，
 * 而不是每次查询都去 join 可能已经不存在的行。
 */
@Data
@TableName("token_usage")
public class TokenUsage {

    @TableId(type = IdType.AUTO)
    private Long id;

    /** 所属会话 id（可为空：团队协作等无头运行场景可能没有绑定普通会话）。 */
    private Long sessionId;

    /** 会话 uuid 快照（会话被彻底删除后仍可追溯）。 */
    private String sessionUuid;

    /** 产出该用量的 assistant 消息 id（可为空：流式过程中失败时还没有 messageId）。 */
    private Long messageId;

    /** 发起人 id（未登录的历史数据为 NULL）。 */
    private Long userId;

    /** 发起人登录名快照。 */
    private String username;

    /** 实际调用的模型名。 */
    private String model;

    /** 模型提供商展示名（便于区分「同名模型不同渠道」）。 */
    private String providerName;

    private Integer promptTokens;

    private Integer completionTokens;

    private Integer cacheHitTokens;

    /** 输入 + 输出（冗余一列，让「总量」这类最常见聚合不必每次做加法）。 */
    private Integer totalTokens;

    /** 该轮模型调用耗时（毫秒）。 */
    private Long durationMs;

    private LocalDateTime createdAt;
}
