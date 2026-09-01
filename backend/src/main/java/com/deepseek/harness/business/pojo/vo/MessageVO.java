package com.deepseek.harness.business.pojo.vo;

import lombok.AllArgsConstructor;
import lombok.Data;

/** 消息视图对象：reasoning / tools / stats / deliverables 已反序列化为 JSON 对象。 */
@Data
@AllArgsConstructor
public class MessageVO {

    private Long id;

    private String role;

    /** HH:mm 展示时间。 */
    private String time;

    private String model;

    private String content;

    private Object reasoning;

    private Object tools;

    private Object stats;

    private Object deliverables;
}
