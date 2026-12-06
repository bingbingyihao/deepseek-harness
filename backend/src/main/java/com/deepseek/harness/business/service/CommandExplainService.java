package com.deepseek.harness.business.service;

import com.deepseek.harness.business.tool.CommandMask;
import com.deepseek.harness.common.BizException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

/**
 * 命令解释服务：让当前生效模型解释一条 Shell 命令的功能与风险。
 *
 * <p>供工具卡「查看完整命令」弹窗与远程命令审批卡使用，独立于对话流，
 * 不落库、不参与会话上下文，仅做一次性说明（不开工具、不执行命令）。
 *
 * <p>三个刻意的设计取舍：
 *
 * <ol>
 *   <li><b>进程内 LRU 缓存</b>：相同命令不必每次重新问模型。单机单用户场景下引 Redis 是过度设计，
 *       本服务是单例 Bean，成员变量天然就是全局缓存（与 {@code RunCommandTool.TailBuffer}
 *       手写缓冲的风格一致，不额外引入 Caffeine 依赖）。
 *   <li><b>缓存 key 只做空白归一化</b>：{@code "ls  -la"} 与 {@code "ls -la"} 视为同一条，
 *       但<b>绝不</b>把路径抽象成占位符——{@code rm -rf /tmp/a} 与 {@code rm -rf /}
 *       模板相同、风险天差地别，那样的缓存是有毒的。命中率低一点没关系，安全优先。
 *   <li><b>解释前先脱敏</b>：命令里常带 {@code -pPASSWORD}、{@code Bearer xxx} 这类凭据，
 *       原样外发会让口令进入第三方模型请求日志，缓存里也会存明文。
 *   <li><b>key 不含模型名</b>：否则换个模型缓存全失效；不满意时由前端「重新解释」按钮强制绕过缓存。
 * </ol>
 */
@Service
@RequiredArgsConstructor
@Slf4j
public class CommandExplainService {

    /** 解释风格提示：简洁中文、说明作用/关键部分/风险/场景，危险命令必须明确警告。 */
    private static final String SYSTEM_PROMPT = "你是终端命令解释助手。用户会发来一条将在服务器上执行的 Shell 命令，请用中文解释这条命令：\n"
            + "1. 它的作用与目的；\n"
            + "2. 关键部分（命令名、参数、管道、重定向、通配符等）分别做什么；\n"
            + "3. 可能的影响或风险（尤其是删除、覆盖、格式化、重启服务、修改系统配置等操作，必须给出明确警告）；\n"
            + "4. 典型使用场景。\n"
            + "命令中出现的 *** 表示已脱敏的敏感信息，无需特别说明。\n"
            + "回答简洁清晰，可少量使用 markdown（列表、代码片段）辅助阅读；只做解释，不要执行该命令。";

    /** 缓存条数上限（每条几百字，500 条约 0.5~2MB，可接受）。 */
    private static final int MAX_ENTRIES = 500;

    /**
     * 解释缓存：accessOrder=true + removeEldestEntry 即构成 LRU。
     *
     * <p>用 {@link Collections#synchronizedMap} 包一层：解释在 SSE 线程里并发触发，
     * 直接在流式回调里读写普通 LinkedHashMap 会有并发风险。
     */
    private final Map<String, String> cache =
            Collections.synchronizedMap(new LinkedHashMap<>(MAX_ENTRIES, 0.75f, true) {
                @Override
                protected boolean removeEldestEntry(Map.Entry<String, String> eldest) {
                    return size() > MAX_ENTRIES;
                }
            });

    private final ProviderService providerService;
    private final DeepSeekClient deepSeekClient;

    /**
     * 调用模型解释命令（走缓存，按部署级配置解析模型）。
     *
     * <p>仅供无用户上下文的内部链路使用；面向用户的入口请用
     * {@link #explain(String, boolean, Long)}，否则用户自己配的模型不会生效。
     */
    public String explain(String command) {
        return explain(command, false, null);
    }

    /**
     * 调用模型解释命令。
     *
     * @param refresh true 表示跳过缓存强制重新解释（前端「重新解释」按钮）
     */
    public String explain(String command, boolean refresh, Long ownerId) {
        if (command == null || command.isBlank()) {
            throw new BizException(400, "待解释的命令不能为空");
        }
        // 先脱敏再计算 key：缓存里只留脱敏后的解释，避免明文口令驻留内存
        String masked = CommandMask.mask(command.trim());
        // 缓存 key 必须带用户维度：模型提供商按 user_id 隔离，
        // 不同用户可能用不同的模型。不带维度的话 A 的解释会被 B 直接命中，
        // 既可能答非所问，也让「我换了模型解释却没变」变得无法解释。
        String key = (ownerId == null ? "shared" : String.valueOf(ownerId)) + "|" + normalizeKey(masked);
        if (!refresh) {
            String cached = cache.get(key);
            if (cached != null) {
                return cached;
            }
        }
        String result = callModel(masked, ownerId);
        // 只在拿到完整文本后才写缓存：流式过程中 put 会存进半截内容
        if (result != null && !result.isBlank() && !result.startsWith("（模型未返回")) {
            cache.put(key, result);
        }
        if (refresh) {
            log.debug("命令解释已强制刷新（跳过缓存）");
        }
        return result;
    }

    /** 清空缓存（设置变更/排障时可用）。 */
    public void clearCache() {
        cache.clear();
    }

    /** 当前缓存条数（供诊断）。 */
    public int cacheSize() {
        return cache.size();
    }

    /**
     * 缓存 key：仅做空白归一化（折叠连续空白、去首尾）。
     *
     * <p>刻意<b>不</b>做语义归一化（如路径占位符化）：那会把风险完全不同的命令映射到同一条解释上。
     */
    private String normalizeKey(String command) {
        return command.replaceAll("\\s+", " ").trim();
    }

    /** 真正调用模型（解释属于轻量辅助功能，强制关闭深度思考以降延迟与开销）。 */
    private String callModel(String maskedCommand, Long ownerId) {
        // 按调用者解析端点：无参版本等价于 resolveEndpoint(null)，
        // 会退化成部署级 yml 配置，用户自己配的模型不生效。
        DeepSeekClient.Endpoint base = providerService.resolveEndpoint(ownerId);
        DeepSeekClient.Endpoint endpoint = new DeepSeekClient.Endpoint(
                base.baseUrl(), base.apiKey(), base.model(), false, base.timeoutSeconds(), base.idleTimeoutSeconds());

        List<Map<String, Object>> messages = new ArrayList<>();
        messages.add(Map.of("role", "system", "content", SYSTEM_PROMPT));
        messages.add(Map.of("role", "user", "content", "请解释以下命令：\n```\n" + maskedCommand + "\n```"));

        StringBuilder out = new StringBuilder();
        deepSeekClient.streamChat(
                endpoint,
                messages,
                null,
                delta -> {
                    if (delta.content() != null) {
                        out.append(delta.content());
                    }
                },
                ignored -> {},
                ignored -> {},
                null);
        String result = out.toString().trim();
        return result.isEmpty() ? "（模型未返回解释内容）" : result;
    }
}
