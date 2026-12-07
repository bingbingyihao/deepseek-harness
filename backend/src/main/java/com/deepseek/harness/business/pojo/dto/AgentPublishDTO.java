package com.deepseek.harness.business.pojo.dto;

import java.util.List;
import lombok.Data;

/**
 * 发布请求体：把 Agent 置为 published，并把使用权限授予指定用户。
 *
 * <p><b>为什么发布与授权合成一个动作</b>：只改状态不给授权，结果是「发布了但没人能打开」；
 * 只给授权不改状态，结果是「有授权但进不去」。两者缺一都会让操作者自己困惑半天，
 * 合成一步之后「发布给谁」就是唯一需要说清楚的事。
 *
 * <p><b>授权是「覆盖」还是「追加」</b>：默认 {@code replace=false}（追加），
 * 因为常见动作是「再给两个人开」；想收回权限时由调用方显式传 {@code replace=true}
 * 提交完整名单——这样「误传空数组」不会在追加语义下变成「什么都不做」而被忽略。
 */
@Data
public class AgentPublishDTO {

    /**
     * 被授权使用者 id 列表。
     *
     * <p>允许为空：先发布状态、稍后再授权是合理流程（例如先让管理员在管理端看到它）。
     * 但空列表 + {@code replace=true} 的语义是「收回全部授权」——这是刻意保留的能力。
     */
    private List<Long> userIds;

    /**
     * 是否用 {@link #userIds} 覆盖现有授权（true），或在其基础上追加（false，默认）。
     *
     * <p>用 Boolean 而非 boolean：null 与 false 同义（追加），
     * 但显式可空能让「没传」在日志与调试里可见。
     */
    private Boolean replace;
}
