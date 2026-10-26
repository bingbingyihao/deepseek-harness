package com.deepseek.harness.business.dao;

import com.deepseek.harness.common.Utf8;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

/**
 * chat_message 各字段的<b>实际可写容量</b>（UTF-8 字节），供落库前预截断使用。
 *
 * <p>解决的问题：列类型决定了硬上限（{@code TEXT}=64KB、{@code MEDIUMTEXT}=16MB），
 * 一旦写入超限，MySQL 直接抛 {@code Data too long for column} 并<b>整条 insert 失败</b>。
 * 早期只有 reasoning/tools 做了 60KB 兜底，而 {@code tool_calls} 一直是 {@code TEXT}：
 * 模型写入一个大文件时，{@code write_file} 的完整 content 会原样存进该列的 JSON 参数里，
 * 轻易越过 64KB，于是「工具调用记录落库失败 → 异常冒泡 → 整轮对话中断」。
 *
 * <p>本类在启动后首次使用时从 {@code information_schema} 读出各列真实类型，按类型换算字节上限，
 * 并对已知的「旧库未执行列迁移」场景自动降级（见 {@link #FALLBACK}）。这样：
 * <ul>
 *   <li>新库（MEDIUMTEXT）走大上限，长工具结果不再被无谓丢弃；</li>
 *   <li>旧库（TEXT）走 64KB 上限，落库前就截断，不会触发整条 insert 失败；</li>
 *   <li>探测失败（无数据源/权限不足）时按 {@link #FALLBACK} 的保守值处理。</li>
 * </ul>
 *
 * <p>上限留了安全余量（{@link #SAFE_RATIO}）并封顶 {@link #MAX_FIELD_BYTES}：既避开
 * MySQL 的 {@code max_allowed_packet}，也避免单条消息把内存与 SSE 回放体积撑爆。
 */
@Component
@Slf4j
public class MessageColumnLimits {

    public static final String CONTENT = "content";
    public static final String REASONING = "reasoning";
    public static final String TOOLS = "tools";
    public static final String TOOL_CALLS = "tool_calls";
    public static final String STATS = "stats";
    public static final String DELIVERABLES = "deliverables";

    private static final int TINYTEXT_BYTES = 255;
    private static final int TEXT_BYTES = 65_535;
    private static final int MEDIUMTEXT_BYTES = 16_777_215;

    /** 安全余量：按列容量的该比例取上限，留出字符集/协议开销。 */
    private static final double SAFE_RATIO = 0.9;

    /**
     * 单字段硬上限：超过此值的聊天消息字段没有正当用途。
     *
     * <p>同时守住两件事：一是 MySQL 的 {@code max_allowed_packet}（默认 64MB，但多字段叠加仍需留量），
     * 二是断线重连的事件回放体积（超大消息会把回放成本推高到不可接受）。
     */
    private static final int MAX_FIELD_BYTES = 1024 * 1024;

    private static final int MIN_FIELD_BYTES = 1_024;

    /**
     * 探测不到时按 schema.sql 当前定义取的保守值。
     *
     * <p>tool_calls / stats / deliverables 仍是 {@code TEXT}：这正是历史库里最先溢出的三列。
     */
    private static final Map<String, Integer> FALLBACK = Map.of(
            CONTENT,
            MEDIUMTEXT_BYTES,
            REASONING,
            MEDIUMTEXT_BYTES,
            TOOLS,
            MEDIUMTEXT_BYTES,
            TOOL_CALLS,
            TEXT_BYTES,
            STATS,
            TEXT_BYTES,
            DELIVERABLES,
            TEXT_BYTES);

    private final JdbcTemplate jdbcTemplate;

    /**
     * 测试用显式覆盖（列名 → 字节上限）；生产环境恒为空。
     *
     * <p>刻意<b>不</b>作为构造器参数：本类只保留 Spring 注入用的单一构造器，
     * 多一个构造器就会让 Spring 无法判断该用哪个（报 No default constructor found）。
     * 测试专用实例改由 {@link #fixed}/{@link #probing} 静态工厂创建后直接赋值。
     */
    private final Map<String, Integer> overrides;

    private final Map<String, Integer> cache = new ConcurrentHashMap<>();

    /** 是否已完成过一次成功的列容量探测（失败时保持 false，以便下次重试）。 */
    private volatile boolean probed;

    /**
     * Spring 注入用构造器：显式标注 {@link Autowired}。
     *
     * <p>必须显式标注：本类另有 private 的测试用构造器，而 Spring 在「存在多个构造器且
     * 都没有 {@code @Autowired}」时无法抉择，会退回寻找无参构造器并报
     * {@code No default constructor found}（私有构造器同样计入候选）。
     *
     * <p>JdbcTemplate 用 {@link ObjectProvider} 取，是为了让本类在没有数据源的环境
     * （如仅加载部分上下文的测试）也能创建：拿不到时退化为「不做探测、按保守上限工作」。
     */
    @Autowired
    public MessageColumnLimits(ObjectProvider<JdbcTemplate> jdbcTemplateProvider) {
        this(jdbcTemplateProvider.getIfAvailable(), Map.of());
    }

    /** 内部/测试用构造器（private，仅供静态工厂调用）。 */
    private MessageColumnLimits(JdbcTemplate jdbcTemplate, Map<String, Integer> overrides) {
        this.jdbcTemplate = jdbcTemplate;
        this.overrides = overrides;
    }

    /**
     * 构造一个不做数据库探测、按给定上限工作的实例（供单测使用）。
     *
     * @param overrides 列名 → 字节上限；未给出的列回落到 {@link #FALLBACK}
     */
    public static MessageColumnLimits fixed(Map<String, Integer> overrides) {
        return new MessageColumnLimits(null, Map.copyOf(overrides));
    }

    /**
     * 构造一个走真实探测流程的实例（供单测覆盖 information_schema 解析路径）。
     *
     * <p>探测路径是生产环境的实际入口，且它会在解析过程中批量写 {@link #cache}
     * （因此 {@link #limitBytes} 不能用 computeIfAbsent），值得单独测。
     */
    public static MessageColumnLimits probing(JdbcTemplate jdbcTemplate) {
        return new MessageColumnLimits(jdbcTemplate, Map.of());
    }

    /** 某列的可用字节上限（UTF-8 字节数）。未知列按 TEXT 处理。 */
    public int limitBytes(String column) {
        Integer cached = cache.get(column);
        if (cached != null) {
            return cached;
        }
        int resolved = resolve(column);
        // 探测过程本身会批量写入 cache（见 ensureProbed），此处用 putIfAbsent 避免覆盖已有值。
        // 注意不能写成 computeIfAbsent：mapping function 内不得修改同一个 map，
        // 而 resolve → ensureProbed 恰恰会写 cache。
        Integer existing = cache.putIfAbsent(column, resolved);
        return existing == null ? resolved : existing;
    }

    /**
     * 把文本截断到该列的容量之内。
     *
     * @return 未超限时返回原串（含 null）；超限时返回按字符边界截断后的前缀
     */
    public String fit(String column, String text) {
        if (text == null) {
            return null;
        }
        int limit = limitBytes(column);
        if (Utf8.byteLength(text) <= limit) {
            return text;
        }
        log.warn("字段 {} 超出列容量 {} 字节，已截断存储（原 {} 字节）", column, limit, Utf8.byteLength(text));
        return Utf8.truncateBytes(text, limit);
    }

    /** 该文本是否会被截断（用于调用方决定是否提示用户/模型）。 */
    public boolean overflows(String column, String text) {
        return text != null && Utf8.byteLength(text) > limitBytes(column);
    }

    private int resolve(String column) {
        Integer override = overrides.get(column);
        if (override != null) {
            return override;
        }
        ensureProbed();
        Integer probedLimit = cache.get(column);
        if (probedLimit != null) {
            return probedLimit;
        }
        return clamp(FALLBACK.getOrDefault(column, TEXT_BYTES));
    }

    /**
     * 首次使用时从 information_schema 读出 chat_message 各列的真实类型与字节容量。
     *
     * <p>结果写入 {@link #cache}。注意本方法会批量写缓存，因此 {@link #limitBytes} 不能用
     * {@code computeIfAbsent}（mapping function 内禁止修改同一个 map）。
     */
    private void ensureProbed() {
        if (probed || jdbcTemplate == null) {
            return;
        }
        synchronized (this) {
            if (probed) {
                return;
            }
            try {
                List<Map<String, Object>> rows = jdbcTemplate.queryForList(
                        "SELECT COLUMN_NAME, DATA_TYPE, CHARACTER_OCTET_LENGTH FROM information_schema.COLUMNS"
                                + " WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'chat_message'");
                Map<String, Integer> probedLimits = new LinkedHashMap<>();
                for (Map<String, Object> row : rows) {
                    String name = lower(valueOf(row, "COLUMN_NAME"));
                    if (name == null || name.isEmpty()) {
                        continue;
                    }
                    Integer bytes = bytesOfType(
                            lower(valueOf(row, "DATA_TYPE")), numberValue(valueOf(row, "CHARACTER_OCTET_LENGTH")));
                    if (bytes != null) {
                        probedLimits.put(name, clamp(bytes));
                    }
                }
                cache.putAll(probedLimits);
                // 只有成功读到结果才置位：查询失败（连接未就绪/权限不足）时保持未探测，
                // 下次落库再试一次，避免整个进程生命周期都用保守值兜底
                probed = true;
                log.info("chat_message 列容量探测完成：{}", probedLimits);
            } catch (Exception e) {
                // 元数据不可读（权限/驱动差异）：按保守值继续，不影响主流程
                log.warn("读取 chat_message 列容量失败，按保守上限处理（下次落库会重试探测）: {}", e.getMessage());
            }
        }
    }

    /** 列类型 → 字节容量；varchar 等按 character_octet_length 取值。 */
    private static Integer bytesOfType(String dataType, Long octetLength) {
        if (dataType == null) {
            return null;
        }
        return switch (dataType) {
            case "tinytext" -> TINYTEXT_BYTES;
            case "text" -> TEXT_BYTES;
            case "mediumtext" -> MEDIUMTEXT_BYTES;
                // longtext 超出 int 表示范围且实际用不到：直接封顶由 clamp 处理
            case "longtext" -> MAX_FIELD_BYTES;
            default -> octetLength == null ? null : (int) Math.min(octetLength, Integer.MAX_VALUE);
        };
    }

    /** 施加安全余量并封顶，得到最终可用字节上限。 */
    private static int clamp(int columnBytes) {
        int safe = (int) Math.floor(columnBytes * SAFE_RATIO);
        return Math.max(Math.min(safe, MAX_FIELD_BYTES), MIN_FIELD_BYTES);
    }

    private static String valueOf(Map<String, Object> row, String key) {
        // 不同驱动返回的列名大小写不一，按忽略大小写取值
        for (Map.Entry<String, Object> entry : row.entrySet()) {
            if (entry.getKey() != null && entry.getKey().equalsIgnoreCase(key)) {
                return entry.getValue() == null ? null : String.valueOf(entry.getValue());
            }
        }
        return null;
    }

    private static Long numberValue(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        try {
            return Long.valueOf(raw.trim());
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private static String lower(String value) {
        return value == null ? null : value.toLowerCase(java.util.Locale.ROOT);
    }
}
