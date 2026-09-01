package com.deepseek.harness.business.pojo.vo;

import lombok.AllArgsConstructor;
import lombok.Data;

/** 工作区视图对象。 */
@Data
@AllArgsConstructor
public class WorkspaceVO {

    private Long id;

    private String name;

    private Boolean active;
}
