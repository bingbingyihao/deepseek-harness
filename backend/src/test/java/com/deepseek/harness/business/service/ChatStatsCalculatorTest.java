package com.deepseek.harness.business.service;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Map;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * 对话统计计算的单测。
 *
 * <p>这些函数决定了用户在「会话统计」里看到的所有数字。此前它们埋在
 * {@code ChatStreamService} 里，只能靠跑完整对话来间接验证；而其中的口径问题
 * （缓存字段各家不一、除零、首 token 未记录）恰恰是最容易算错又最不容易发现的地方——
 * 界面上一个「0%」看起来永远像是「真的没命中缓存」。
 */
class ChatStatsCalculatorTest {

    @Test
    @DisplayName("基础统计：轮次/步数/耗时/token 都按要求格式化")
    void 基础统计() {
        Map<String, Object> stats = ChatStatsCalculator.buildStats(
                10_000, // inputTokens
                2_500, // outputTokens
                8_000, // cacheHit
                2_000, // cacheMiss
                true, // cacheKnown
                1_000L, // start
                1_500L, // firstTokenAt（500ms 后首 token）
                7, // steps
                3, // rounds
                4_000L, // toolMs
                10_000L); // totalMs

        assertThat(stats).containsEntry("turns", 3);
        assertThat(stats).containsEntry("steps", 7);
        assertThat(stats).containsEntry("llmTime", "10.0s");
        assertThat(stats).containsEntry("toolTime", "4.0s");
        assertThat(stats).containsEntry("firstToken", "0.5s");
        // 2500 tokens / 10s
        assertThat(stats).containsEntry("tokPerSec", "250.0");
        // 8000 / (8000+2000) = 80%
        assertThat(stats).containsEntry("cacheHit", "80%");
        assertThat(stats).containsEntry("inputTokens", "10.0k");
        assertThat(stats).containsEntry("outputTokens", "2.5k");
    }

    @Test
    @DisplayName("模型未上报缓存字段时显示占位符，而不是误导性的 0%")
    void 缓存口径未知时用占位符() {
        Map<String, Object> stats = ChatStatsCalculator.buildStats(1_000, 100, 0, 0, false, 0L, 0L, 1, 1, 0L, 1_000L);
        assertThat(stats).containsEntry("cacheHit", ChatStatsCalculator.UNKNOWN);
    }

    @Test
    @DisplayName("缓存命中与未命中都为 0 时不出现除零")
    void 缓存分母为零() {
        Map<String, Object> stats = ChatStatsCalculator.buildStats(0, 0, 0, 0, true, 0L, 0L, 0, 1, 0L, 0L);
        // Math.max(分母, 1) 兜底：结果要是 "0%"，不能是 "NaN%"
        assertThat(stats).containsEntry("cacheHit", "0%");
    }

    @Test
    @DisplayName("总耗时为 0 时按 1ms 兜底，输出速率不出现 Infinity/NaN")
    void 总耗时为零不崩() {
        Map<String, Object> stats = ChatStatsCalculator.buildStats(100, 50, 0, 0, true, 0L, 0L, 1, 1, 0L, 0L);
        String tokPerSec = String.valueOf(stats.get("tokPerSec"));
        assertThat(tokPerSec).doesNotContain("Infinity").doesNotContain("NaN");
    }

    @Test
    @DisplayName("未记录首 token 时间时退回总耗时")
    void 首token未记录() {
        Map<String, Object> stats = ChatStatsCalculator.buildStats(100, 50, 0, 0, true, 1_000L, 0L, 1, 1, 0L, 3_000L);
        assertThat(stats).containsEntry("firstToken", "3.0s");
    }

    @Test
    @DisplayName("DeepSeek 口径：直接读 prompt_cache_hit_tokens")
    void 解析deepseek缓存字段() {
        Map<String, Object> usage = new HashMap<>();
        usage.put("prompt_cache_hit_tokens", 8000);
        usage.put("prompt_cache_miss_tokens", 2000);
        long[] got = ChatStatsCalculator.cacheTokensOf(usage, 10_000);
        assertThat(got).containsExactly(8000L, 2000L);
    }

    @Test
    @DisplayName("OpenAI 口径：从 prompt_tokens_details.cached_tokens 推导的未命中数")
    void 解析openai缓存字段() {
        Map<String, Object> details = new HashMap<>();
        details.put("cached_tokens", 6000);
        Map<String, Object> usage = new HashMap<>();
        usage.put("prompt_tokens_details", details);
        long[] got = ChatStatsCalculator.cacheTokensOf(usage, 10_000);
        // 未上报 miss，用 prompt - cached 推导
        assertThat(got).containsExactly(6000L, 4000L);
    }

    @Test
    @DisplayName("Anthropic 口径：cache_read_input_tokens")
    void 解析anthropic缓存字段() {
        Map<String, Object> usage = new HashMap<>();
        usage.put("cache_read_input_tokens", 300);
        long[] got = ChatStatsCalculator.cacheTokensOf(usage, 1_000);
        assertThat(got).containsExactly(300L, 700L);
    }

    @Test
    @DisplayName("一个缓存字段都没有时返回 null（口径未知，不能按 0 计）")
    void 无缓存字段返回null() {
        assertThat(ChatStatsCalculator.cacheTokensOf(null, 100)).isNull();
        assertThat(ChatStatsCalculator.cacheTokensOf(new HashMap<>(), 100)).isNull();
    }

    @Test
    @DisplayName("命中数大于 prompt 时未命中按 0 兜底，不出现负数")
    void 命中数异常不出现负数() {
        Map<String, Object> usage = new HashMap<>();
        usage.put("prompt_cache_hit_tokens", 500);
        long[] got = ChatStatsCalculator.cacheTokensOf(usage, 100);
        assertThat(got[1]).isZero();
    }

    @Test
    @DisplayName("longOf 对缺失与类型不符返回 0")
    void longOf容错() {
        Map<String, Object> usage = new LinkedHashMap<>();
        usage.put("a", 5);
        usage.put("b", "not-a-number");
        assertThat(ChatStatsCalculator.longOf(usage, "a")).isEqualTo(5);
        assertThat(ChatStatsCalculator.longOf(usage, "b")).isZero();
        assertThat(ChatStatsCalculator.longOf(usage, "missing")).isZero();
        assertThat(ChatStatsCalculator.longOf(null, "a")).isZero();
    }

    @Test
    @DisplayName("nullableLongOf 区分「没上报」与「上报了 0」")
    void nullableLongOf区分缺失与零() {
        Map<String, Object> usage = new LinkedHashMap<>();
        usage.put("zero", 0);
        assertThat(ChatStatsCalculator.nullableLongOf(usage, "zero")).isZero();
        assertThat(ChatStatsCalculator.nullableLongOf(usage, "missing")).isNull();
        assertThat(ChatStatsCalculator.nullableLongOf(null, "zero")).isNull();
    }

    @Test
    @DisplayName("格式化：k 与秒保留一位小数")
    void 格式化() {
        assertThat(ChatStatsCalculator.formatK(0)).isEqualTo("0.0k");
        assertThat(ChatStatsCalculator.formatK(1234)).isEqualTo("1.2k");
        assertThat(ChatStatsCalculator.formatSec(0)).isEqualTo("0.0s");
        assertThat(ChatStatsCalculator.formatSec(1500)).isEqualTo("1.5s");
    }
}
