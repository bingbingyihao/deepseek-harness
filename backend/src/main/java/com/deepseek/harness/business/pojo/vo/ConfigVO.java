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

    private Map<String, List<String>> options;
}
