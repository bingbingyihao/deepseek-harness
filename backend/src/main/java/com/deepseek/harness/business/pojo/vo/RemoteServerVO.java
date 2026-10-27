package com.deepseek.harness.business.pojo.vo;

import com.deepseek.harness.business.pojo.entity.RemoteServer;
import lombok.Data;

/**
 * 服务器视图对象。
 *
 * <p><b>刻意不包含任何密码/私钥字段</b>：只回 {@link #passwordConfigured} 布尔值，
 * 与 {@code ProviderVO.apiKeyConfigured} 同一策略——前端能显示「已配置」但拿不到明文，
 * 即使前端被 XSS 或请求被本地嗅探，也读不到凭证。
 */
@Data
public class RemoteServerVO {

    private Long id;

    private String name;

    private String host;

    private Integer port;

    private String username;

    /** password / key。 */
    private String authType;

    /** 是否已保存密码（不返回密码本身）。 */
    private boolean passwordConfigured;

    /** 私钥路径（路径不是密钥内容，允许回显以便用户核对；密钥文件本身仍留在磁盘）。 */
    private String keyPath;

    /** 是否已完成 host key 指纹确认。 */
    private boolean hostKeyVerified;

    /** 已确认的指纹（供用户核对，非机密）。 */
    private String hostKeyFp;

    private String remark;

    private boolean enabled;

    public static RemoteServerVO of(RemoteServer s) {
        RemoteServerVO vo = new RemoteServerVO();
        vo.setId(s.getId());
        vo.setName(s.getName());
        vo.setHost(s.getHost());
        vo.setPort(s.getPort() == null ? 22 : s.getPort());
        vo.setUsername(s.getUsername());
        vo.setAuthType(s.getAuthType() == null || s.getAuthType().isBlank() ? "password" : s.getAuthType());
        vo.setPasswordConfigured(
                s.getPasswordCipher() != null && !s.getPasswordCipher().isBlank());
        vo.setKeyPath(s.getKeyPath());
        vo.setHostKeyVerified(s.getHostKeyFp() != null && !s.getHostKeyFp().isBlank());
        vo.setHostKeyFp(s.getHostKeyFp());
        vo.setRemark(s.getRemark());
        vo.setEnabled(s.getEnabled() == null || s.getEnabled() == 1);
        return vo;
    }
}
