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

    /**
     * 列出该用户的提供商（自己的 + 历史全局兜底）。
     *
     * <p>旧签名保留，委托给 {@code list(null)}：服务内部有些调用点（无登录上下文，
     * 如团队协作的无头运行）本来就没有用户概念，它们拿到的是历史全局配置。
     */
    public List<ProviderVO> list() {
        return list(null);
    }

    /**
     * 列出指定用户的提供商。
     *
     * @param userId 当前登录用户；null 表示无用户上下文，只列历史全局行
     */
    public List<ProviderVO> list(Long userId) {
        // 只在「他名下一条都没有」时播种（判据见 ensureSeeded，不含共享行）
        ensureSeeded(userId);
        return selectOwned(userId).stream().map(p -> toVO(p, userId)).toList();
    }

    /**
     * 查该用户可见的提供商：自己的优先，其次是历史全局行（user_id IS NULL）。
     *
     * <p>为什么要带 NULL：升级前的数据全是全局的，严格按 user_id 过滤会让人
     * 「一个提供商都看不到」，顶栏直接空白。带上它们作兜底，用户新增/修改后
     * 就有了属于自己的记录。
     */
    private List<ModelProvider> selectOwned(Long userId) {
        LambdaQueryWrapper<ModelProvider> q = new LambdaQueryWrapper<>();
        if (userId == null) {
            q.isNull(ModelProvider::getUserId);
        } else {
            q.and(w -> w.eq(ModelProvider::getUserId, userId).or().isNull(ModelProvider::getUserId));
        }
        return providerMapper.selectList(q.orderByAsc(ModelProvider::getId));
    }

    /**
     * 只查「真正属于该用户」的提供商（不含 user_id IS NULL 的共享兜底行）。
     *
     * <p>这个区分是必须的。{@link #selectOwned} 是「可见范围」，
     * 而这里回答的是「他名下有没有自己的配置」——两者混用会导致两个 bug：
     * <ol>
     *   <li>只要库里存在一条共享兜底行，新用户就以为自己"已经有提供商了"，
     *       于是 {@code ensureSeeded} 不再为他播种，所有用户共用同一条；</li>
     *   <li>共享行的 active 被当成"我的活跃项"，用户切换模型时彼此干扰。</li>
     * </ol>
     */
    private List<ModelProvider> selectMine(Long userId) {
        if (userId == null) {
            return List.of();
        }
        return providerMapper.selectList(new LambdaQueryWrapper<ModelProvider>()
                .eq(ModelProvider::getUserId, userId)
                .orderByAsc(ModelProvider::getId));
    }

    /** 新增提供商；若该用户还没有任何活跃提供商则自动激活。 */
    public ProviderVO create(ProviderSaveDTO dto) {
        return create(dto, null);
    }

    /**
     * 为指定用户新增提供商。
     *
     * <p>「自动激活」的判据改为<b>该用户自己</b>是否已有活跃项：
     * 否则 B 用户新建的第一个模型永远不会自动激活（因为 A 用户已有 active 行）。
     */
    public ProviderVO create(ProviderSaveDTO dto, Long userId) {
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
        provider.setUserId(userId);
        provider.setProviderKey(key);
        provider.setName(name.trim());
        provider.setBaseUrl(baseUrl);
        provider.setApiKey(dto.getApiKey() == null ? "" : dto.getApiKey().trim());
        provider.setModel(model);
        provider.setContextWindow(normalizeWindow(dto.getContextWindow()));
        provider.setThinking(thinking ? 1 : 0);
        provider.setEnabled(dto.getEnabled() == null || dto.getEnabled() ? 1 : 0);
        provider.setActive(hasActiveProvider(userId) ? 0 : 1);
        providerMapper.insert(provider);
        return toVO(provider);
    }

    /** 局部更新；apiKey 为空字符串表示保持原值（修改时无需重输）。 */
    public ProviderVO update(Long id, ProviderSaveDTO dto) {
        return update(id, dto, null);
    }

    /** 局部更新（限定在 userId 可见范围内，防止改到别人的提供商）。 */
    public ProviderVO update(Long id, ProviderSaveDTO dto, Long userId) {
        ModelProvider provider = require(id, userId);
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
        delete(id, null);
    }

    /** 删除提供商（限定在 userId 可见范围内，防止删到别人的）。 */
    public void delete(Long id, Long userId) {
        ModelProvider provider = require(id, userId);
        providerMapper.deleteById(id);
        if (provider.getActive() != null && provider.getActive() == 1) {
            activateFirstIfNone(userId);
        }
    }

    /** 设为当前生效提供商（同时清除<b>该用户</b>其它提供商的 active 标记）。 */
    public ProviderVO activate(Long id) {
        return activate(id, null);
    }

    /** 设为当前生效提供商（只在该用户范围内切换，绝不影响别人正在用的）。 */
    public ProviderVO activate(Long id, Long userId) {
        ModelProvider provider = require(id, userId);
        // 关键：只清「属于该用户」的 active 标记。
        // 无条件清全部会把其它用户正在使用的活跃项一起置 0，属于真实的跨用户串数据。
        ModelProvider clear = new ModelProvider();
        clear.setActive(0);
        providerMapper.update(
                clear,
                new LambdaQueryWrapper<ModelProvider>()
                        .eq(ModelProvider::getActive, 1)
                        .eq(userId != null, ModelProvider::getUserId, userId)
                        .isNull(userId == null, ModelProvider::getUserId));
        provider.setActive(1);
        provider.setEnabled(1);
        providerMapper.updateById(provider);
        return toVO(provider);
    }

    /** 当前活跃提供商（未启用时视为无）。 */
    public ModelProvider active() {
        return active(null);
    }

    /**
     * 该用户当前活跃且启用的提供商。
     *
     * <p>查找顺序：先找属于本人的 active 行，没有再回落到历史全局行（user_id IS NULL）。
     * 这个顺序很重要——否则老用户升级后永远读到全局那条，
     * 导致「我明明切了新模型却没生效」。
     */
    public ModelProvider active(Long userId) {
        ensureSeeded(userId);
        try {
            // 第一轮：只认「属于本人」的活跃项。
            // 共享行（user_id IS NULL）的 active 不代表任何人的选择，
            // 混进这一轮会让用户切换模型时互相干扰。
            for (ModelProvider p : selectMine(userId)) {
                boolean on = p.getActive() != null && p.getActive() == 1;
                boolean enabled = p.getEnabled() == null || p.getEnabled() == 1;
                if (on && enabled) {
                    return p;
                }
            }
            // 第二轮：兜底。本人没有任何活跃项时，才使用共享行作为默认模型。
            // 这样「默认提供给所有用户」的那条能真正起作用，但不会盖过用户自己的选择。
            for (ModelProvider p : selectOwned(userId)) {
                boolean on = p.getActive() != null && p.getActive() == 1;
                boolean enabled = p.getEnabled() == null || p.getEnabled() == 1;
                if (on && enabled) {
                    return p;
                }
            }
        } catch (Exception e) {
            log.debug("读取活跃提供商失败: {}", e.getMessage());
        }
        return null;
    }

    /**
     * 解析本次模型调用实际使用的端点。
     *
     * <p>存在活跃提供商时以其配置为准（apiKey/model/baseUrl 逐项回退 yml）；
     * 否则完全回退 DeepSeekProperties（保持原有行为）。
     */
    public DeepSeekClient.Endpoint resolveEndpoint() {
        return resolveEndpoint(null);
    }

    /**
     * 解析指定用户本次模型调用使用的端点。
     *
     * <p>这是「按用户隔离」真正生效的地方：每个用户用自己的 baseUrl/apiKey/model，
     * 互不干扰。userId 为 null 时（无登录上下文，如团队无头运行）沿用历史全局配置。
     */
    public DeepSeekClient.Endpoint resolveEndpoint(Long userId) {
        ModelProvider provider = active(userId);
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
        ensureSeeded(null);
    }

    /**
     * 为指定用户播种默认提供商。
     *
     * <p><b>判据是「他自己名下一条都没有」，不是「他能看到什么」。</b>
     * {@code selectOwned} 会带上 user_id IS NULL 的共享兜底行，用它做判据会导致：
     * 只要库里存在一条共享行，任何新用户都不会被播种，所有人共用那一条——
     * 正是「admin 的 3 个里那个没绑定的也被其他用户查出来」的成因。
     *
     * <p>无用户上下文（无头运行/后台内部调用）不播种：那种场景应该用 yml 配置，
     * 凭空造一条无主记录反而会污染「共享兜底」那一行。
     */
    private void ensureSeeded(Long userId) {
        if (userId == null) {
            return;
        }
        try {
            if (!selectMine(userId).isEmpty()) {
                return;
            }
        } catch (Exception e) {
            // 表尚未初始化（schema 未执行）时静默降级，避免阻塞启动
            log.warn("model_provider 表不可用，跳过种子初始化: {}", e.getMessage());
            return;
        }
        ModelProvider seed = new ModelProvider();
        seed.setUserId(userId);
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
            log.info("已为用户 {} 自动创建默认 DeepSeek 模型提供商（可在 设置-模型 中修改）", userId);
        } catch (Exception e) {
            log.warn("创建默认模型提供商失败: {}", e.getMessage());
        }
    }

    private boolean hasActiveProvider() {
        return hasActiveProvider(null);
    }

    /** 该用户是否已有活跃提供商（只看自己的 + 兜底全局行）。 */
    private boolean hasActiveProvider(Long userId) {
        try {
            for (ModelProvider p : selectOwned(userId)) {
                if (p.getActive() != null && p.getActive() == 1) {
                    return true;
                }
            }
        } catch (Exception e) {
            log.debug("检查活跃提供商失败: {}", e.getMessage());
        }
        return false;
    }

    private void activateFirstIfNone() {
        activateFirstIfNone(null);
    }

    /** 该用户没有活跃项时，把他的第一个提供商设为活跃。 */
    private void activateFirstIfNone(Long userId) {
        if (hasActiveProvider(userId)) {
            return;
        }
        List<ModelProvider> owned = selectOwned(userId);
        if (!owned.isEmpty()) {
            ModelProvider first = owned.get(0);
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
        return require(id, null);
    }

    /**
     * 取提供商，并校验它在 {@code userId} 的可见范围内。
     *
     * <p><b>归属校验不能省</b>：只按 id 查询会让任何登录用户通过改请求里的 id
     * 去修改/删除别人的模型配置（含 apiKey）。这里把「不存在」和「不属于你」
     * 统一回 404，避免泄露「某个 id 是否存在」。
     */
    private ModelProvider require(Long id, Long userId) {
        if (id == null) {
            throw new BizException(400, "缺少提供商 id");
        }
        ModelProvider provider = providerMapper.selectById(id);
        if (provider == null) {
            throw new BizException(404, "模型提供商不存在: " + id);
        }
        if (userId != null) {
            boolean mine = userId.equals(provider.getUserId());
            boolean global = provider.getUserId() == null;
            if (!mine && !global) {
                throw new BizException(404, "模型提供商不存在: " + id);
            }
        }
        return provider;
    }

    private ProviderVO toVO(ModelProvider p) {
        return toVO(p, null);
    }

    /**
     * 实体 → 视图对象。
     *
     * @param userId 当前登录用户，用于标注 {@code shared}：
     *               {@code user_id IS NULL} 的行是「默认提供给所有用户」的共享兜底，
     *               前端需要据此区分「这是我自己的」还是「系统给的默认」，
     *               否则用户会以为共享那条是自己建的、然后去改它。
     */
    private ProviderVO toVO(ModelProvider p, Long userId) {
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
        // 共享行：不属于任何具体用户（user_id IS NULL），对所有用户可见但不可改
        vo.setShared(p.getUserId() == null);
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
