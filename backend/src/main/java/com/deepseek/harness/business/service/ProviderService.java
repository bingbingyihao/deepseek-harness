package com.deepseek.harness.business.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.deepseek.harness.business.config.DeepSeekProperties;
import com.deepseek.harness.business.dao.ModelProviderMapper;
import com.deepseek.harness.business.pojo.dto.ProviderSaveDTO;
import com.deepseek.harness.business.pojo.entity.ModelProvider;
import com.deepseek.harness.business.pojo.vo.ProviderVO;
import com.deepseek.harness.common.BizException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;

/** 模型提供商服务：提供商增删改查、内置预设与当前对话所用模型端点解析。 */
@Service
@RequiredArgsConstructor
@Slf4j
public class ProviderService {

    private final ModelProviderMapper providerMapper;
    private final DeepSeekProperties props;

    /** 未显式配置 contextWindow 时采用的默认上下文窗口（token）。 */
    private static final long DEFAULT_CONTEXT_WINDOW = 1_000_000L;

    /** 内置预设（新条目需同步前端「从预设添加」的展示）。 */
    private static final List<Map<String, Object>> PRESETS = buildPresets();

    private static List<Map<String, Object>> buildPresets() {
        List<Map<String, Object>> list = new ArrayList<>();
        list.add(preset("deepseek", "DeepSeek", "https://api.deepseek.com", "deepseek-chat", true, "官方推荐，自带深度思考"));
        list.add(preset("openai", "OpenAI", "https://api.openai.com/v1", "gpt-4o-mini", false, "OpenAI 官方接口"));
        list.add(preset(
                "moonshot", "Moonshot（Kimi）", "https://api.moonshot.cn/v1", "moonshot-v1-8k", false, "月之暗面 Kimi"));
        list.add(preset("zhipu", "智谱 GLM", "https://open.bigmodel.cn/api/paas/v4", "glm-4-flash", false, "智谱开放平台"));
        list.add(preset(
                "qwen",
                "通义千问",
                "https://dashscope.aliyuncs.com/compatible-mode/v1",
                "qwen-plus",
                false,
                "阿里云百炼（DashScope）"));
        list.add(preset(
                "siliconflow", "硅基流动", "https://api.siliconflow.cn/v1", "deepseek-ai/DeepSeek-V3", false, "聚合多家模型"));
        list.add(preset("ollama", "Ollama（本地）", "http://localhost:11434/v1", "qwen2.5:7b", false, "本地模型，无需 Key"));
        list.add(preset("custom", "自定义", "", "", false, "任意 OpenAI 兼容接口"));
        return List.copyOf(list);
    }

    private static Map<String, Object> preset(
            String key, String name, String baseUrl, String model, boolean thinking, String note) {
        Map<String, Object> p = new LinkedHashMap<>();
        p.put("key", key);
        p.put("name", name);
        p.put("baseUrl", baseUrl);
        p.put("model", model);
        p.put("thinking", thinking);
        p.put("note", note);
        return p;
    }

    /** 内置预设列表。 */
    public List<Map<String, Object>> presets() {
        return PRESETS;
    }

    public List<ProviderVO> list() {
        ensureSeeded();
        return providerMapper
                .selectList(new LambdaQueryWrapper<ModelProvider>().orderByAsc(ModelProvider::getId))
                .stream()
                .map(this::toVO)
                .toList();
    }

    /** 新增提供商；若当前还没有任何活跃提供商则自动激活。 */
    public ProviderVO create(ProviderSaveDTO dto) {
        String key = blankToDefault(dto.getProviderKey(), "custom");
        Map<String, Object> preset = findByKey(key);
        String name = requireText(dto.getName(), "请输入提供商名称");
        String baseUrl = hasText(dto.getBaseUrl())
                ? dto.getBaseUrl().trim()
                : preset == null ? null : (String) preset.get("baseUrl");
        if (!hasText(baseUrl)) {
            throw new BizException(400, "请输入接口地址（baseUrl）");
        }
        String model =
                hasText(dto.getModel()) ? dto.getModel().trim() : preset == null ? null : (String) preset.get("model");
        if (!hasText(model)) {
            throw new BizException(400, "请输入默认模型名");
        }
        boolean thinking = dto.getThinking() != null
                ? dto.getThinking()
                : preset == null ? "deepseek".equals(key) : Boolean.TRUE.equals(preset.get("thinking"));

        ModelProvider provider = new ModelProvider();
        provider.setProviderKey(key);
        provider.setName(name.trim());
        provider.setBaseUrl(baseUrl);
        provider.setApiKey(dto.getApiKey() == null ? "" : dto.getApiKey().trim());
        provider.setModel(model);
        provider.setContextWindow(normalizeWindow(dto.getContextWindow()));
        provider.setThinking(thinking ? 1 : 0);
        provider.setEnabled(dto.getEnabled() == null || dto.getEnabled() ? 1 : 0);
        provider.setActive(hasActiveProvider() ? 0 : 1);
        providerMapper.insert(provider);
        return toVO(provider);
    }

    /** 局部更新；apiKey 为空字符串表示保持原值（修改时无需重输）。 */
    public ProviderVO update(Long id, ProviderSaveDTO dto) {
        ModelProvider provider = require(id);
        if (dto.getName() != null) provider.setName(requireText(dto.getName(), "名称不能为空"));
        if (dto.getProviderKey() != null && !dto.getProviderKey().isBlank()) {
            provider.setProviderKey(dto.getProviderKey().trim());
        }
        if (dto.getBaseUrl() != null) {
            String url = requireText(dto.getBaseUrl(), "接口地址不能为空").trim();
            provider.setBaseUrl(url);
        }
        if (Boolean.TRUE.equals(dto.getClearApiKey())) {
            // 显式清空已保存的 Key（与“留空不变”区分）
            provider.setApiKey("");
        } else if (dto.getApiKey() != null && StringUtils.hasText(dto.getApiKey())) {
            provider.setApiKey(dto.getApiKey().trim());
        }
        if (dto.getModel() != null) {
            provider.setModel(requireText(dto.getModel(), "默认模型名不能为空").trim());
        }
        boolean resetContextWindow = false;
        if (dto.getContextWindow() != null) {
            Long normalized = normalizeWindow(dto.getContextWindow());
            provider.setContextWindow(normalized);
            // 传 0/负数表示「恢复默认窗口」：normalizeWindow 会归为 null，
            // 而 updateById 默认跳过 null 字段（MyBatis-Plus NOT_NULL 策略），
            // 不显式 set null 的话用户清空后旧值会继续生效——「改了但没生效」最难排查。
            resetContextWindow = normalized == null;
        }
        if (dto.getThinking() != null) provider.setThinking(dto.getThinking() ? 1 : 0);
        if (dto.getEnabled() != null) provider.setEnabled(dto.getEnabled() ? 1 : 0);
        providerMapper.updateById(provider);
        if (resetContextWindow) {
            providerMapper.update(
                    null,
                    new com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper<ModelProvider>()
                            .eq(ModelProvider::getId, provider.getId())
                            .set(ModelProvider::getContextWindow, null));
            provider.setContextWindow(null);
        }
        return toVO(provider);
    }

    public void delete(Long id) {
        ModelProvider provider = require(id);
        providerMapper.deleteById(id);
        if (provider.getActive() != null && provider.getActive() == 1) {
            activateFirstIfNone();
        }
    }

    /** 设为当前生效提供商（同时清除其它提供商 active 标记）。 */
    public ProviderVO activate(Long id) {
        ModelProvider provider = require(id);
        ModelProvider clear = new ModelProvider();
        clear.setActive(0);
        providerMapper.update(clear, new LambdaQueryWrapper<ModelProvider>().eq(ModelProvider::getActive, 1));
        provider.setActive(1);
        provider.setEnabled(1);
        providerMapper.updateById(provider);
        return toVO(provider);
    }

    /** 当前活跃提供商（未启用时视为无）。 */
    public ModelProvider active() {
        ensureSeeded();
        return providerMapper.selectOne(new LambdaQueryWrapper<ModelProvider>()
                .eq(ModelProvider::getActive, 1)
                .eq(ModelProvider::getEnabled, 1)
                .last("LIMIT 1"));
    }

    /**
     * 解析本次模型调用实际使用的端点。
     *
     * <p>存在活跃提供商时以其配置为准（apiKey/model/baseUrl 逐项回退 yml）；
     * 否则完全回退 DeepSeekProperties（保持原有行为）。
     */
    public DeepSeekClient.Endpoint resolveEndpoint() {
        ModelProvider provider = active();
        if (provider == null) {
            return new DeepSeekClient.Endpoint(
                    props.getBaseUrl(),
                    props.getApiKey(),
                    props.getModel(),
                    props.isThinkingEnabled(),
                    props.getTimeoutSeconds(),
                    props.getIdleTimeoutSeconds());
        }
        String apiKey = hasText(provider.getApiKey()) ? provider.getApiKey().trim() : props.getApiKey();
        String baseUrl = hasText(provider.getBaseUrl()) ? provider.getBaseUrl().trim() : props.getBaseUrl();
        String model = hasText(provider.getModel()) ? provider.getModel().trim() : props.getModel();
        boolean thinking = provider.getThinking() == null || provider.getThinking() == 1;
        return new DeepSeekClient.Endpoint(
                baseUrl, apiKey, model, thinking, props.getTimeoutSeconds(), props.getIdleTimeoutSeconds());
    }

    private void ensureSeeded() {
        try {
            if (providerMapper.selectCount(null) > 0) {
                return;
            }
        } catch (Exception e) {
            // 表尚未初始化（schema 未执行）时静默降级，避免阻塞启动
            log.warn("model_provider 表不可用，跳过种子初始化: {}", e.getMessage());
            return;
        }
        ModelProvider seed = new ModelProvider();
        seed.setProviderKey("deepseek");
        seed.setName("DeepSeek");
        seed.setBaseUrl(props.getBaseUrl());
        seed.setApiKey("");
        seed.setModel(props.getModel());
        seed.setThinking(props.isThinkingEnabled() ? 1 : 0);
        seed.setEnabled(1);
        seed.setActive(1);
        try {
            providerMapper.insert(seed);
            log.info("已自动创建默认 DeepSeek 模型提供商（可在 设置-模型 中修改）");
        } catch (Exception e) {
            log.warn("创建默认模型提供商失败: {}", e.getMessage());
        }
    }

    private boolean hasActiveProvider() {
        return providerMapper.selectCount(new LambdaQueryWrapper<ModelProvider>().eq(ModelProvider::getActive, 1)) > 0;
    }

    private void activateFirstIfNone() {
        if (hasActiveProvider()) {
            return;
        }
        ModelProvider first = providerMapper.selectOne(new LambdaQueryWrapper<ModelProvider>()
                .orderByAsc(ModelProvider::getId)
                .last("LIMIT 1"));
        if (first != null) {
            first.setActive(1);
            providerMapper.updateById(first);
        }
    }

    private Map<String, Object> findByKey(String key) {
        return PRESETS.stream()
                .filter(p -> key.equals(p.get("key")))
                .findFirst()
                .orElse(null);
    }

    private ModelProvider require(Long id) {
        if (id == null) {
            throw new BizException(400, "缺少提供商 id");
        }
        ModelProvider provider = providerMapper.selectById(id);
        if (provider == null) {
            throw new BizException(404, "模型提供商不存在: " + id);
        }
        return provider;
    }

    private ProviderVO toVO(ModelProvider p) {
        ProviderVO vo = new ProviderVO();
        vo.setId(p.getId());
        vo.setProviderKey(p.getProviderKey());
        vo.setName(p.getName());
        vo.setBaseUrl(p.getBaseUrl());
        vo.setApiKeyConfigured(hasText(p.getApiKey()));
        vo.setModel(p.getModel());
        vo.setContextWindow(p.getContextWindow());
        vo.setThinking(p.getThinking() != null && p.getThinking() == 1);
        vo.setEnabled(p.getEnabled() == null || p.getEnabled() == 1);
        vo.setActive(p.getActive() != null && p.getActive() == 1);
        return vo;
    }

    /** contextWindow 仅接受正数；null/≤0 表示使用默认值。 */
    private Long normalizeWindow(Long value) {
        return value != null && value > 0 ? value : null;
    }

    /** 当前生效模型的上下文窗口（token），未配置/无活跃提供商时回退默认值。 */
    public long activeWindowTokens() {
        try {
            ModelProvider provider = active();
            if (provider != null && provider.getContextWindow() != null && provider.getContextWindow() > 0) {
                return provider.getContextWindow();
            }
        } catch (Exception e) {
            // 表不可用/查询失败时回退默认值
        }
        return DEFAULT_CONTEXT_WINDOW;
    }

    /**
     * 发给模型的历史内容 token 预算：按当前模型窗口自适应（窗口的 70% 但至少保留 2k、
     * 并为系统提示/技能/工具定义与单轮输出预留余量），避免小窗口模型（如 8k 的 Kimi）
     * 拿到超出其窗口的历史而报错。
     */
    public int historyBudgetTokens() {
        long window = activeWindowTokens();
        long budget = (long) (window * 0.7);
        budget = Math.min(budget, window - 20_000);
        return (int) Math.max(budget, 2_000);
    }

    private String blankToDefault(String value, String def) {
        return hasText(value) ? value.trim() : def;
    }

    private String requireText(String value, String message) {
        if (!hasText(value)) {
            throw new BizException(400, message);
        }
        return value;
    }

    private boolean hasText(String value) {
        return StringUtils.hasText(value);
    }
}
