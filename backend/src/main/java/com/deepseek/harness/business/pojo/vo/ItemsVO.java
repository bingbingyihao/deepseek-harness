package com.deepseek.harness.business.pojo.vo;

import java.util.List;
import lombok.AllArgsConstructor;
import lombok.Data;

/** 列表响应包装：{ "items": [...] }。 */
@Data
@AllArgsConstructor
public class ItemsVO<T> {

    private List<T> items;
}
