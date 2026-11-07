package com.deepseek.harness.business.pojo.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import java.time.LocalDateTime;
import lombok.Data;

/**
 * 派活任务实体：一次派活 = 一条任务。
 *
 * <p>为什么要独立成表而不是只看群消息：用户需要知道「谁在干什么、干到哪了、为什么失败」，
 * 消息流是自然语言叙述，不适合做状态查询；前端任务面板也要按状态刷新。
 */
@Data
@TableName("team_task")
public class TeamTask {

    public static final String STATUS_PENDING = "pending";
    public static final String STATUS_RUNNING = "running";
    public static final String STATUS_DONE = "done";
    public static final String STATUS_FAILED = "failed";
    public static final String STATUS_CANCELLED = "cancelled";

    @TableId(type = IdType.AUTO)
    private Long id;

    private Long groupId;

    /** 迭代轮次：用户每提一次新意见 +1。 */
    private Integer round;

    private String roleKey;

    private String stage;

    private String instruction;

    private String summary;

    private String status;

    private String error;

    private Integer durationMs;

    private Long sessionId;

    private LocalDateTime createdAt;

    private LocalDateTime finishedAt;

    /** 是否已经结束（完成/失败/取消）。 */
    public boolean settled() {
        return STATUS_DONE.equals(status) || STATUS_FAILED.equals(status) || STATUS_CANCELLED.equals(status);
    }
}
