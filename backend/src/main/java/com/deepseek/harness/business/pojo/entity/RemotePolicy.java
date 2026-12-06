package com.deepseek.harness.business.pojo.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import java.time.LocalDateTime;
import lombok.Data;

/**
 * 远程命令审批策略（全局单行配置，取值见 {@code RemotePolicies}）。
 *
 * <p>为什么独立成表而不并入 app_config：本机升级到该功能时，app_config 是<b>已存在</b>的表，
 * 给它加列意味着「没执行迁移语句的旧库」会在 SQL 层直接报错——而 app_config 正是对话顶栏
 * （模型/权限等 pill）的数据源，读失败会让整个对话界面不可用。
 * 独立成表则天然向后兼容：表不存在时按最保守的「逐条确认」工作（见 ConfigService#remotePolicy），
 * 不阻断任何既有功能。
 */
@Data
@TableName("remote_policy")
public class RemotePolicy {

    @TableId(type = IdType.AUTO)
    private Long id;

    /**
     * 归属用户 id（sys_user.id）。
     *
     * <p><b>null 的语义</b>：历史数据（本分支之前写入的行）没有归属人。
     * 查询时统一用两种语义区分（见 docs/design/user-isolation/ 第二节）：
     *
     * <ul>
     *   <li>「我的」（写操作前校验归属）：{@code user_id = ?}，匹配不到 null；</li>
     *   <li>「我能用的」（运行期兜底）：{@code user_id = ? OR user_id IS NULL}。</li>
     * </ul>
     */
    private Long userId;

    /** 策略取值：逐条确认 / 只读自动 / 统一允许。 */
    private String mode;

    private LocalDateTime updatedAt;
}
