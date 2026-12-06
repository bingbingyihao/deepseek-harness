package com.deepseek.harness.business.service;

import com.deepseek.harness.business.dao.VisionConfigMapper;
import com.deepseek.harness.business.pojo.dto.VisionSaveDTO;
import com.deepseek.harness.business.pojo.entity.VisionConfig;
import com.deepseek.harness.business.pojo.vo.VisionConfigVO;
import com.deepseek.harness.common.BizException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;

/**
 * 图片识别（多模态）配置服务：单行配置的读写、内置预设与生效判断。
 *
 * <p>配置独立于「设置-模型」的对话提供商：这样既能用千问 VL 做图片识别，
 * 又能继续用 DeepSeek 做对话。若未单独填写 API Key，则由
 * {@link ImageRecognitionService} 回退到当前生效的对话提供商。
 */
@Service
@RequiredArgsConstructor
@Slf4j
public class VisionConfigService {

    /** 单张图片大小上限（MB）的允许区间。 */
    private static final int MIN_IMAGE_MB = 1;

    private static final int MAX_IMAGE_MB = 50;

    /** 单次识别图片数量上限的允许区间。 */
    private static final int MIN_IMAGES = 1;

    private static final int MAX_IMAGES = 20;

    /** 单次识别超时的允许区间（秒）。 */
    private static final int MIN_TIMEOUT = 10;

    private static final int MAX_TIMEOUT = 600;

    /** 附加识别指令的最大长度（与 schema 列宽一致）。 */
    private static final int MAX_EXTRA_PROMPT = 2000;

    /** 内置预设（新条目需同步前端「从预设添加」的展示）。 */
    private static final List<Map<String, Object>> PRESETS = buildPresets();

    private final VisionConfigMapper mapper;

    private static List<Map<String, Object>> buildPresets() {
        List<Map<String, Object>> list = new ArrayList<>();
        list.add(preset(
                "qwen",
                "通义千问 VL（推荐）",
                "https://dashscope.aliyuncs.com/compatible-mode/v1",
                "qwen-vl-max",
                "阿里云百炼（DashScope）多模态，中文与 OCR 表现好"));
        list.add(preset(
                "qwen",
                "通义千问 VL Plus（更快更省）",
                "https://dashscope.aliyuncs.com/compatible-mode/v1",
                "qwen-vl-plus",
                "同接口的轻量档，适合日常截图问答"));
        list.add(preset("zhipu", "智谱 GLM-4V", "https://open.bigmodel.cn/api/paas/v4", "glm-4v-flash", "智谱开放平台多模态模型"));
        list.add(preset("openai", "OpenAI GPT-4o", "https://api.openai.com/v1", "gpt-4o-mini", "OpenAI 官方多模态接口"));
        list.add(preset(
                "siliconflow",
                "硅基流动（Qwen-VL）",
                "https://api.siliconflow.cn/v1",
                "Qwen/Qwen2.5-VL-72B-Instruct",
                "聚合平台，可调用多家多模态模型"));
        list.add(preset("ollama", "Ollama（本地）", "http://localhost:11434/v1", "qwen2.5vl:7b", "本地多模态，无需 Key"));
        list.add(preset("custom", "自定义", "", "", "任意 OpenAI 兼容多模态接口"));
        return List.copyOf(list);
    }

    private static Map<String, Object> preset(String key, String name, String baseUrl, String model, String note) {
        Map<String, Object> p = new LinkedHashMap<>();
        p.put("key", key);
        p.put("name", name);
        p.put("baseUrl", baseUrl);
        p.put("model", model);
        p.put("note", note);
        return p;
    }

    /** 内置预设列表。 */
    public List<Map<String, Object>> presets() {
        return PRESETS;
    }

    /** 读取配置视图（不存在时自动创建默认行，便于前端直接编辑）。 */
    public VisionConfigVO get(Long userId) {
        return toVO(getOrCreate(userId));
    }

    /**
     * 保存配置；apiKey 非空表示重填，clearApiKey=true 表示清空（留空则保持原值）。
     *
     * <p>启用图片识别时要求 baseUrl 与 model 均已填写；未启用则允许留空保存草稿。
     */
    public VisionConfigVO save(VisionSaveDTO dto, Long userId) {
        VisionConfig config = getOrCreate(userId);
        if (dto.getProviderKey() != null && StringUtils.hasText(dto.getProviderKey())) {
            config.setProviderKey(dto.getProviderKey().trim());
        }
        if (dto.getName() != null && StringUtils.hasText(dto.getName())) {
            config.setName(dto.getName().trim());
        }
        // baseUrl/model 显式传空串表示「清空」（存空串而非 null，避免 MyBatis-Plus 忽略 null 而删不掉旧值）
        if (dto.getBaseUrl() != null) config.setBaseUrl(trimToEmpty(dto.getBaseUrl()));
        config.setApiKey(resolveSecret(dto.getApiKey(), dto.getClearApiKey(), config.getApiKey()));
        if (dto.getModel() != null) config.setModel(trimToEmpty(dto.getModel()));
        if (dto.getMaxImageMb() != null) {
            config.setMaxImageMb(clamp(dto.getMaxImageMb(), MIN_IMAGE_MB, MAX_IMAGE_MB, "单张图片大小上限"));
        }
        if (dto.getMaxImages() != null) {
            config.setMaxImages(clamp(dto.getMaxImages(), MIN_IMAGES, MAX_IMAGES, "单次识别图片数量上限"));
        }
        if (dto.getTimeoutSeconds() != null) {
            config.setTimeoutSeconds(clamp(dto.getTimeoutSeconds(), MIN_TIMEOUT, MAX_TIMEOUT, "识别超时"));
        }
        if (dto.getAllowRemote() != null) config.setAllowRemote(dto.getAllowRemote() ? 1 : 0);
        if (dto.getExtraPrompt() != null) {
            String extra = trimToNull(dto.getExtraPrompt());
            if (extra != null && extra.length() > MAX_EXTRA_PROMPT) {
                throw new BizException(400, "附加识别指令不能超过 " + MAX_EXTRA_PROMPT + " 字");
            }
            config.setExtraPrompt(extra);
        }
        boolean enabled = dto.getEnabled() != null ? dto.getEnabled() : isEnabled(config);
        if (enabled) {
            if (!StringUtils.hasText(config.getBaseUrl())) {
                throw new BizException(400, "启用图片识别需要填写接口地址（baseUrl）");
            }
            if (!StringUtils.hasText(config.getModel())) {
                throw new BizException(400, "启用图片识别需要填写模型名（如 qwen-vl-max）");
            }
        }
        config.setEnabled(enabled ? 1 : 0);
        normalize(config);
        if (config.getId() == null) {
            mapper.insert(config);
        } else {
            mapper.updateById(config);
        }
        return toVO(config);
    }

    /** 是否已启用图片识别（表不可用时视为未启用，不影响其它功能）。 */
    public boolean isEnabled(Long userId) {
        try {
            return isEnabled(getOrCreate(userId));
        } catch (Exception e) {
            log.warn("读取图片识别配置失败，按未启用处理: {}", e.getMessage());
            return false;
        }
    }

    /**
     * 是否已具备可用配置（启用 + 已填接口地址与模型）。
     *
     * <p>用于判断是否把 recognize_image 工具下发给模型；Key 是否可用留到实际调用时校验
     * （Key 可由当前对话提供商回退提供）。
     */
    public boolean isUsable(Long userId) {
        try {
            VisionConfig config = getOrCreate(userId);
            return isEnabled(config)
                    && StringUtils.hasText(config.getBaseUrl())
                    && StringUtils.hasText(config.getModel());
        } catch (Exception e) {
            log.warn("读取图片识别配置失败，按不可用处理: {}", e.getMessage());
            return false;
        }
    }

    /** 读取配置原文（供识别服务组装端点与限额）。 */
    public VisionConfig load(Long userId) {
        return getOrCreate(userId);
    }

    private boolean isEnabled(VisionConfig config) {
        return config.getEnabled() != null && config.getEnabled() == 1;
    }

    /**
     * 读取「我的」配置；没有则新建一行默认配置（默认关闭，避免未配置就暴露工具）。
     *
     * <p><b>不能用 {@code selectList(null).get(0)}</b>：那会读到别人的配置
     * （顺序不确定），是本次隔离要修掉的核心问题之一。
     *
     * <p>也不回落到历史全局行：写入方向必须严格限定在「我的」，
     * 否则会改掉共享行、进而改掉所有人的默认值。
     */
    private VisionConfig getOrCreate(Long userId) {
        List<VisionConfig> rows = selectMine(userId);
        if (!rows.isEmpty()) {
            normalize(rows.get(0));
            return rows.get(0);
        }
        VisionConfig config = new VisionConfig();
        // 归属由服务端写入
        config.setUserId(userId);
        config.setEnabled(0);
        config.setProviderKey("qwen");
        config.setName("通义千问 VL");
        config.setBaseUrl("https://dashscope.aliyuncs.com/compatible-mode/v1");
        config.setApiKey("");
        config.setModel("qwen-vl-max");
        config.setMaxImageMb(10);
        config.setMaxImages(6);
        config.setTimeoutSeconds(120);
        config.setAllowRemote(0);
        mapper.insert(config);
        return config;
    }

    /** 只查「我的」那行（userId 为 null 时不加条件，供内部链路使用）。 */
    private List<VisionConfig> selectMine(Long userId) {
        var wrapper = new com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper<VisionConfig>();
        Ownership.mine(wrapper, VisionConfig::getUserId, userId);
        return mapper.selectList(wrapper.orderByAsc(VisionConfig::getId));
    }

    /** 兜底补齐历史行中缺失/越界的字段（不写库，仅在内存中修正展示与使用值）。 */
    private void normalize(VisionConfig config) {
        if (config.getProviderKey() == null || config.getProviderKey().isBlank()) {
            config.setProviderKey("qwen");
        }
        if (config.getName() == null || config.getName().isBlank()) {
            config.setName("通义千问 VL");
        }
        config.setMaxImageMb(clampOrDefault(config.getMaxImageMb(), 10, MIN_IMAGE_MB, MAX_IMAGE_MB));
        config.setMaxImages(clampOrDefault(config.getMaxImages(), 6, MIN_IMAGES, MAX_IMAGES));
        config.setTimeoutSeconds(clampOrDefault(config.getTimeoutSeconds(), 120, MIN_TIMEOUT, MAX_TIMEOUT));
        if (config.getAllowRemote() == null) {
            config.setAllowRemote(0);
        }
        if (config.getEnabled() == null) {
            config.setEnabled(0);
        }
    }

    private int clampOrDefault(Integer value, int fallback, int min, int max) {
        if (value == null || value <= 0) {
            return fallback;
        }
        return Math.min(Math.max(value, min), max);
    }

    private int clamp(Integer value, int min, int max, String label) {
        if (value == null) {
            return min;
        }
        if (value < min || value > max) {
            throw new BizException(400, label + "需在 " + min + "~" + max + " 之间");
        }
        return value;
    }

    private VisionConfigVO toVO(VisionConfig config) {
        VisionConfigVO vo = new VisionConfigVO();
        vo.setId(config.getId());
        vo.setEnabled(isEnabled(config));
        vo.setProviderKey(config.getProviderKey());
        vo.setName(config.getName());
        vo.setBaseUrl(config.getBaseUrl());
        vo.setApiKeyConfigured(StringUtils.hasText(config.getApiKey()));
        vo.setApiKeyFromProvider(!StringUtils.hasText(config.getApiKey()));
        vo.setModel(config.getModel());
        vo.setMaxImageMb(config.getMaxImageMb() == null ? 10 : config.getMaxImageMb());
        vo.setMaxImages(config.getMaxImages() == null ? 6 : config.getMaxImages());
        vo.setTimeoutSeconds(config.getTimeoutSeconds() == null ? 120 : config.getTimeoutSeconds());
        vo.setAllowRemote(config.getAllowRemote() != null && config.getAllowRemote() == 1);
        vo.setExtraPrompt(config.getExtraPrompt());
        return vo;
    }

    /**
     * 密钥类字段的更新语义：显式清空标记优先；否则仅当提交非空值时覆盖；
     * 其余情况（缺省/空串且未标记清空）保持原值。
     */
    private String resolveSecret(String submitted, Boolean clear, String current) {
        if (Boolean.TRUE.equals(clear)) {
            return "";
        }
        return StringUtils.hasText(submitted) ? submitted.trim() : current;
    }

    /** 空/空白一律归一为空串（用于可清空的列，空串可被 MyBatis-Plus 正常写入）。 */
    private String trimToEmpty(String value) {
        String trimmed = trimToNull(value);
        return trimmed == null ? "" : trimmed;
    }

    private String trimToNull(String value) {
        if (value == null) {
            return null;
        }
        String trimmed = value.trim();
        return trimmed.isEmpty() ? null : trimmed;
    }
}
