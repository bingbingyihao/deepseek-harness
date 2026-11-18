package com.deepseek.harness.business.pojo.vo;

import lombok.AllArgsConstructor;
import lombok.Data;

/** 工作区视图对象。 */
@Data
@AllArgsConstructor
public class WorkspaceVO {

    private Long id;

    private String name;

    /** 工作区根目录（可能为空）。 */
    private String path;

    /**
     * 是否为临时会话的工作区（临时目录）。
     *
     * <p>前端据此在侧栏分组头与顶栏打「临时」标记：临时工作区的产物是可弃的，
     * 删除会话会连目录一起清理，与用户真正的项目文件夹完全不同。
     */
    private boolean temp;
}
