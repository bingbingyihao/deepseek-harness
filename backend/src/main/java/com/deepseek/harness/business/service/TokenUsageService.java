package com.deepseek.harness.business.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.deepseek.harness.business.dao.TokenUsageMapper;
import com.deepseek.harness.business.pojo.entity.TokenUsage;
import java.time.LocalDateTime;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

/**
 * Token 消耗记录与统计。
 *
 * <p><b>写入是「尽力而为」的</b>：{@link #record} 内部吞掉所有异常只记日志。
 * 理由与「版本快照失败不影响对话」一致——统计是附加能力，
 * 一次 insert 失败（表没建、字段超长）绝不能让用户那一轮对话白跑。
 *
 * <p><b>读取全部走聚合查询</b>：后台页面看的是「总量/趋势/分布」，
 * 这些用 SQL 聚合一次算完，不把明细拉到内存里循环累加（几十万行时会直接卡死浏览器）。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class TokenUsageService {

    private final TokenUsageMapper tokenUsageMapper;

    /**
     * 记录一次模型调用的 token 消耗。
     *
     * @param sessionId 会话 id（可空）
     * @param sessionUuid 会话 uuid 快照（可空）
     * @param messageId 关联的 assistant 消息 id（可空）
     * @param userId 发起人 id（可空，未登录的历史链路）
     * @param username 发起人登录名快照（可空）
     * @param model 模型名
     * @param providerName 提供商展示名
     * @param promptTokens 输入 token
     * @param completionTokens 输出 token
     * @param cacheHitTokens 缓存命中 token
     * @param durationMs 该次调用耗时
     */
    public void record(
            Long sessionId,
            String sessionUuid,
            Long messageId,
            Long userId,
            String username,
            String model,
            String providerName,
            long promptTokens,
            long completionTokens,
            long cacheHitTokens,
            long durationMs) {
        try {
            TokenUsage usage = new TokenUsage();
            usage.setSessionId(sessionId);
            usage.setSessionUuid(sessionUuid);
            usage.setMessageId(messageId);
            usage.setUserId(userId);
            usage.setUsername(username);
            usage.setModel(truncate(model, 200));
            usage.setProviderName(truncate(providerName, 100));
            usage.setPromptTokens(toInt(promptTokens));
            usage.setCompletionTokens(toInt(completionTokens));
            usage.setCacheHitTokens(toInt(cacheHitTokens));
            usage.setTotalTokens(toInt(promptTokens + completionTokens));
            usage.setDurationMs(Math.max(durationMs, 0));
            usage.setCreatedAt(LocalDateTime.now());
            tokenUsageMapper.insert(usage);
        } catch (Exception e) {
            // 统计失败不影响对话本身（与版本快照同一原则）
            log.warn("写入 token 消耗记录失败（不影响本轮对话）: {}", e.getMessage());
        }
    }

    /**
     * token 数转 int。
     *
     * <p>单次调用的 token 数不可能溢出 int（单请求上限约 100 万），
     * 这里仍做一次夹取，防止异常数据把列写溢出导致整条记录丢失。
     */
    private static Integer toInt(long value) {
        if (value < 0) {
            return 0;
        }
        return value > Integer.MAX_VALUE ? Integer.MAX_VALUE : (int) value;
    }

    private static String truncate(String value, int max) {
        if (value == null) {
            return null;
        }
        return value.length() <= max ? value : value.substring(0, max);
    }

    /**
     * 消耗明细分页（后台表格）。
     *
     * @param sessionId 只看某个会话（可空）
     * @param userId 只看某个用户（可空）
     */
    public Map<String, Object> page(Long sessionId, Long userId, long pageNo, long pageSize) {
        LambdaQueryWrapper<TokenUsage> wrapper = new LambdaQueryWrapper<>();
        if (sessionId != null) {
            wrapper.eq(TokenUsage::getSessionId, sessionId);
        }
        if (userId != null) {
            wrapper.eq(TokenUsage::getUserId, userId);
        }
        wrapper.orderByDesc(TokenUsage::getId);
        Page<TokenUsage> result = tokenUsageMapper.selectPage(
                new Page<>(Math.max(pageNo, 1), Math.min(Math.max(pageSize, 1), 200)), wrapper);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("items", result.getRecords());
        out.put("total", result.getTotal());
        out.put("page", result.getCurrent());
        out.put("size", result.getSize());
        return out;
    }

    /** 汇总统计（后台概览/消耗页顶部卡片）。 */
    public Map<String, Object> summary() {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("totalPromptTokens", sum("prompt_tokens"));
        out.put("totalCompletionTokens", sum("completion_tokens"));
        out.put("totalCacheHitTokens", sum("cache_hit_tokens"));
        out.put("totalTokens", sum("total_tokens"));
        out.put("totalCalls", tokenUsageMapper.countAll());
        return out;
    }

    /** 允许求和的列白名单。 */
    private static final java.util.Set<String> SUMMABLE_COLUMNS =
            java.util.Set.of("prompt_tokens", "completion_tokens", "cache_hit_tokens", "total_tokens");

    /**
     * 按列求和，列名必须命中白名单。
     *
     * <p>为什么要这层校验：{@code sumField} 用的是 {@code ${}}（直接拼进 SQL，不是 {@code #{}} 参数占位），
     * MyBatis 不会为它做任何转义。当前调用方都传常量，但白名单让「未来有人把外部值传进来」
     * 从「静默变成注入漏洞」降级为「直接抛异常」。
     */
    private long sum(String column) {
        if (!SUMMABLE_COLUMNS.contains(column)) {
            throw new IllegalArgumentException("不允许求和的列: " + column);
        }
        return tokenUsageMapper.sumField(column);
    }

    /** 最近 N 天的消耗趋势。 */
    public List<Map<String, Object>> dailyTrend(int days) {
        return tokenUsageMapper.dailyTrend(Math.min(Math.max(days, 1), 365));
    }

    /** 按模型的消耗分布。 */
    public List<Map<String, Object>> byModel() {
        return tokenUsageMapper.byModel();
    }

    /** 消耗最多的前 N 个用户。 */
    public List<Map<String, Object>> topUsers(int limit) {
        return tokenUsageMapper.topUsers(Math.min(Math.max(limit, 1), 100));
    }
}
