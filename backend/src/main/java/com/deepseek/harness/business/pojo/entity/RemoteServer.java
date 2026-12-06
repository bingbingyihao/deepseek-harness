package com.deepseek.harness.business.pojo.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import java.time.LocalDateTime;
import lombok.Data;

/**
 * 远程服务器配置（设置-服务器）。
 *
 * <p>密码以 AES-GCM 密文存放（见 {@code CryptoService}），<b>永不下发给模型</b>，
 * 也不随任何 VO 返回明文——接口只回 {@code passwordConfigured} 布尔值。
 */
@Data
@TableName("remote_server")
public class RemoteServer {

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

    /** 展示名（如 prod-web）；模型与用户在对话中只看到这个名字。 */
    private String name;

    private String host;

    private Integer port;

    private String username;

    /** 认证方式：password / key。 */
    private String authType;

    /** 密码密文（AES-GCM，见 CryptoService）；key 认证时为空。 */
    private String passwordCipher;

    /** 私钥文件路径（authType=key 时使用）。 */
    private String keyPath;

    /** 首次连接经用户确认的 host key 指纹（SHA256:...）；为空表示尚未确认，需先确认再连接。 */
    private String hostKeyFp;

    /** 备注/用途说明（帮助用户区分环境）。 */
    private String remark;

    /** 是否启用：1 是 / 0 否。 */
    private Integer enabled;

    private LocalDateTime createdAt;

    private LocalDateTime updatedAt;
}
