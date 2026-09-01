package com.deepseek.harness.business.pojo.vo;

import lombok.AllArgsConstructor;
import lombok.Data;

/** 上下文占用视图对象（单位 k tokens）。 */
@Data
@AllArgsConstructor
public class ContextVO {

    private double used;

    private double total;
}
