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

    private Map<String, List<String>> options;
}
