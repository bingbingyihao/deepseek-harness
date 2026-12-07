package com.deepseek.harness.business.pojo.vo;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.List;
import lombok.extern.slf4j.Slf4j;

/**
 * {@code agent.allowed_skills} / {@code allowed_tools} 这两个 JSON 列的解析工具。
 *
 * <h2>为什么解析失败要「当空处理」而不是抛异常</h2>
 *
 * <p>这两列只由本服务写入（{@code AgentService} 里统一序列化），出现脏值的唯一途径是
 * 「手工改库」或「将来某次序列化改动忘了兼容」。此时抛异常会把整个 Agent 列表接口打成 500，
 * 用户看到的是「Agent 全没了」——而且连编辑入口都进不去，只能去改库。
 *
 * <p>退化成空集（不注入技能 / 不限制工具以外的能力）虽然语义是收紧的，
 * 但它是<b>可见且可修复</b>的：页面会发现「少了几个技能」，管理端重新保存一次即可。
 * 反过来「当成全部技能」才是危险的默认值——那等于配置丢失后悄悄放开了能力。
 *
 * <p>注意：这里对 {@code allowedTools} 的「解析失败」也返回空列表，
 * 但 {@code AgentVO#toolsRestricted} 由「原始字符串是否非空」决定，
 * 因此脏值会表现为「做了限制、但一个工具都不给」——同样是收紧方向。
 */
@Slf4j
public final class AgentJson {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private AgentJson() {}

    /**
     * 解析 id 数组（技能）。
     *
     * @return 永不为 null；空/空白/null 入参返回空列表
     */
    public static List<Long> parseIds(String json) {
        if (json == null || json.isBlank()) {
            return List.of();
        }
        try {
            List<Long> ids = MAPPER.readValue(json, new TypeReference<List<Long>>() {});
            return ids == null
                    ? List.of()
                    : ids.stream().filter(java.util.Objects::nonNull).toList();
        } catch (Exception e) {
            log.warn("解析技能 id 列表失败（按空处理，请检查 agent.allowed_skills 的取值）: {}", json);
            return List.of();
        }
    }

    /**
     * 解析字符串数组（工具名）。
     *
     * @return 永不为 null；空/空白/null 入参返回空列表
     */
    public static List<String> parseNames(String json) {
        if (json == null || json.isBlank()) {
            return List.of();
        }
        try {
            List<String> names = MAPPER.readValue(json, new TypeReference<List<String>>() {});
            if (names == null) {
                return List.of();
            }
            return names.stream()
                    .filter(java.util.Objects::nonNull)
                    .map(String::trim)
                    .filter(s -> !s.isEmpty())
                    .toList();
        } catch (Exception e) {
            log.warn("解析工具名列表失败（按空处理，请检查 agent.allowed_tools 的取值）: {}", json);
            return List.of();
        }
    }

    /**
     * 序列化 id 列表；空列表写成 {@code null}（语义 = 不注入技能，与库里既有默认一致）。
     *
     * <p>统一在这里做「null 与空数组等价」的归一，避免调用方各写一遍：
     * 若有时写 {@code []}、有时写 {@code null}，读出来的列表虽然一样，
     * 但 {@code AgentVO#toolsRestricted} 这类「看原始值」的判断会漂移。
     */
    public static String writeIds(List<Long> ids) {
        if (ids == null || ids.isEmpty()) {
            return null;
        }
        try {
            return MAPPER.writeValueAsString(ids);
        } catch (Exception e) {
            return null;
        }
    }

    /**
     * 序列化工具名列表。
     *
     * <p>{@code null} = 不限制（保持 null）；空列表 = 一个都不给（写成 {@code []}）。
     * 这两者的区别是有意义的，不能像 {@link #writeIds} 那样归一。
     */
    public static String writeNames(List<String> names) {
        if (names == null) {
            return null;
        }
        try {
            return MAPPER.writeValueAsString(names);
        } catch (Exception e) {
            return null;
        }
    }
}
