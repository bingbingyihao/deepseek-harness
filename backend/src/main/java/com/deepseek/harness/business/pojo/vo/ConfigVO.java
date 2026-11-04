package com.deepseek.harness.business.pojo.vo;

import java.util.List;
import java.util.Map;
import lombok.AllArgsConstructor;
import lombok.Data;

/** 配置视图对象：当前值 + 可选值列表。 */
@Data
@AllArgsConstructor
public class ConfigVO {

    private String model;

    private String preset;

    private String permission;

    private String thinking;

    /**
     * 服务器命令执行（远程 ssh_* 工具）的审批策略，与会话权限<b>相互独立</b>。
     *
     * <p>单独一项而不复用 {@link #permission}：本地改文件点的一次「允许」不应该
     * 顺带把生产服务器的审批也放开，两者的风险量级完全不同。
     */
    private String remotePolicy;

    /**
     * GMSSH 的访问地址（形如 {@code http://127.0.0.1:8081}）。
     *
     * <p><b>空串表示未部署 GMSSH，前端据此隐藏入口按钮</b>——这比在前端硬编码一个跳转地址
     * 更可靠：地址取决于部署在哪台机器、映射到哪个端口，只有部署方知道；前端拿到空值就
     * 不渲染按钮，用户不会点到一个必然打不开的链接。
     *
     * <p>值来自环境变量 {@code HARNESS_GMSSH_URL}（见 HarnessProperties#gmsshUrl）；
     * Docker 部署时由 compose 按 GMSSH_PORT 拼好。
     */
    private String gmsshUrl;

    private Map<String, List<String>> options;
}
