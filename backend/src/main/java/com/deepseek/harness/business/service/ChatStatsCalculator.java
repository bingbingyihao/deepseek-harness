package com.deepseek.harness.business.service;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 对话统计的纯计算与格式化。
 *
 * <p><b>为什么抽成独立类</b>：这些方法原本散在 {@code ChatStreamService} 里（约 90 行），
 * 却没有任何一个依赖该服务的状态——输入是 usage 数字与耗时，输出是一份展示用 Map。
 * 把它们留在主服务里有两个代价：主服务更难读，且这些纯函数无法脱离庞大的依赖图单独测试。
 *
 * <p>全部方法都是 {@code static}：没有状态、没有副作用，调用方不必持有实例，
 * 单测也不需要 Spring 上下文。
 */
public final class ChatStatsCalculator {

    /** 模型不上报缓存字段时的占位（显示 0% 会误导用户以为「缓存完全没命中」）。 */
    public static final String UNKNOWN = "—";

    private ChatStatsCalculator() {}

    /**
     * 依据累积 usage 与耗时生成会话统计（前端「会话统计」弹窗直接渲染这份 Map）。
     *
     * @param inputTokens 输入 token 总数
     * @param outputTokens 输出 token 总数
     * @param cacheHit 缓存命中的输入 token 数
     * @param cacheMiss 缓存未命中的输入 token 数
     * @param cacheKnown 模型是否上报过缓存字段（false 时缓存命中率显示占位符）
     * @param start 本轮开始的毫秒时间戳
     * @param firstTokenAt 首个 token 到达的毫秒时间戳（0 表示未记录）
     * @param steps 工具调用步数
     * @param rounds 模型调用轮次
     * @param toolMs 工具执行累计毫秒
     * @param totalMs 本轮总耗时毫秒
     * @return 可直接序列化给前端的统计 Map
     */
    public static Map<String, Object> buildStats(
            long inputTokens,
            long outputTokens,
            long cacheHit,
            long cacheMiss,
            boolean cacheKnown,
            long start,
            long firstTokenAt,
            int steps,
            int rounds,
            long toolMs,
            long totalMs) {
        // 兜底为 1ms：除零会得到 Infinity/NaN，序列化成 JSON 后前端渲染成 "Infinity"
        double totalSec = Math.max(totalMs, 1) / 1000.0;
        long firstTokenMs = firstTokenAt > 0 ? firstTokenAt - start : totalMs;
        // 模型未上报任何缓存字段时口径未知，显示占位符而非误导性的 0%
        String cacheHitPct =
                !cacheKnown ? UNKNOWN : Math.round(cacheHit * 100.0 / Math.max(cacheHit + cacheMiss, 1)) + "%";

        Map<String, Object> stats = new LinkedHashMap<>();
        stats.put("turns", rounds);
        stats.put("steps", steps);
        stats.put("llmTime", formatSec(totalMs));
        stats.put("toolTime", String.format("%.1fs", toolMs / 1000.0));
        stats.put("firstToken", formatSec(firstTokenMs));
        stats.put("tokPerSec", String.format("%.1f", outputTokens / totalSec));
        stats.put("cacheHit", cacheHitPct);
        stats.put("inputTokens", formatK(inputTokens));
        stats.put("outputTokens", formatK(outputTokens));
        return stats;
    }

    /**
     * 从单轮 usage 中解析缓存命中 / 未命中的 prompt token 数。
     *
     * <p>各家 OpenAI 兼容接口口径不一：DeepSeek 直接给 {@code prompt_cache_hit_tokens} 与
     * {@code prompt_cache_miss_tokens}；OpenAI / 火山 / 硅基流动等只给
     * {@code prompt_tokens_details.cached_tokens}，此时用 {@code prompt_tokens - cached} 推导未命中量。
     * 一个字段都没有（厂商不上报或本轮无 usage）时返回 {@code null}，表示口径未知，
     * 不能按 0 计入统计。
     *
     * @return {@code [命中 tokens, 未命中 tokens]}，未知时为 {@code null}
     */
    public static long[] cacheTokensOf(Map<String, Object> usage, long promptTokens) {
        if (usage == null) {
            return null;
        }
        Long hit = nullableLongOf(usage, "prompt_cache_hit_tokens");
        if (hit == null) {
            hit = nullableLongOf(usage, "cache_read_input_tokens");
        }
        if (hit == null) {
            Object details = usage.get("prompt_tokens_details");
            if (details instanceof Map<?, ?> map) {
                hit = nullableLongOf(castMap(map), "cached_tokens");
            }
        }
        if (hit == null) {
            return null;
        }
        Long miss = nullableLongOf(usage, "prompt_cache_miss_tokens");
        if (miss == null) {
            miss = Math.max(promptTokens - hit, 0);
        }
        return new long[] {hit, miss};
    }

    /** 取 usage 里的 long 值（缺失或类型不符时返回 0）。 */
    public static long longOf(Map<String, Object> usage, String key) {
        if (usage == null) {
            return 0;
        }
        Object value = usage.get(key);
        return value instanceof Number num ? num.longValue() : 0;
    }

    /** 取 usage 里的 long 值（缺失时返回 null，用于区分「没上报」与「上报了 0」）。 */
    public static Long nullableLongOf(Map<String, Object> map, String key) {
        if (map == null) {
            return null;
        }
        Object value = map.get(key);
        return value instanceof Number num ? num.longValue() : null;
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> castMap(Map<?, ?> map) {
        return (Map<String, Object>) map;
    }

    /** token 数的人类可读形式（12345 → "12.3k"）。 */
    public static String formatK(long tokens) {
        return String.format("%.1fk", tokens / 1000.0);
    }

    /** 毫秒的人类可读形式（1500 → "1.5s"）。 */
    public static String formatSec(long ms) {
        return String.format("%.1fs", ms / 1000.0);
    }
}
