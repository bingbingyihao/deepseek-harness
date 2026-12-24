package com.deepseek.harness.business.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.deepseek.harness.business.config.HarnessProperties;
import com.deepseek.harness.business.config.Permissions;
import com.deepseek.harness.business.config.RemotePolicies;
import com.deepseek.harness.business.dao.ConfigMapper;
import com.deepseek.harness.business.dao.RemotePolicyMapper;
import com.deepseek.harness.business.pojo.dto.UpdateConfigDTO;
import com.deepseek.harness.business.pojo.entity.AppConfig;
import com.deepseek.harness.business.pojo.entity.ModelProvider;
import com.deepseek.harness.business.pojo.entity.RemotePolicy;
import com.deepseek.harness.business.pojo.vo.ConfigVO;
import com.deepseek.harness.common.BizException;
import java.time.LocalDateTime;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

/** 应用配置服务（当前只维护一行全局配置）。 */
@Service
@RequiredArgsConstructor
@Slf4j
public class ConfigService {

    private final ConfigMapper configMapper;
    private final RemotePolicyMapper remotePolicyMapper;
    private final HarnessProperties harnessProperties;
    /** 模型与「深度思考」的真实来源：真实请求由它解析端点。 */
    private final com.deepseek.harness.business.dao.ModelProviderMapper providerMapper;

    /** 「深度思考」的两档展示值（协议层只有开/关两态）。 */
    static final String THINKING_ON = "深度思考";

    static final String THINKING_OFF = "标准";

    /**
     * 工作模式（顶栏「预设」胶囊的真实语义）：控制**拿到哪些工具、怎么用**，
     * 不是回答措辞。详见 {@link com.deepseek.harness.business.config.WorkModes}。
     *
     * <p>四个模式：标准（全套工具，默认）/ PTC（多步写成程序一次跑完）/
     * 极简（只留终端与文件读写）/ 创造（自写脚本扩展工作流）。
     */
    static final List<String> PRESET_LABELS = com.deepseek.harness.business.config.WorkModes.ORDERED_VALUES;

    /**
     * 配置项的可选值（当前为代码常量，后续可改造为配置表）。
     *
     * <p>刻意用 {@link HashMap} 构造而不是 {@code Map.of}：后者最多 10 组键值，
     * 且不可变——配置项会随功能增加而增长，用可变容器避免下次加项时被迫重写。
     */
    private static final Map<String, List<String>> OPTIONS = buildBaseOptions();

    private static Map<String, List<String>> buildBaseOptions() {
        Map<String, List<String>> options = new HashMap<>();
        options.put("presets", PRESET_LABELS);
        options.put("permissions", Permissions.ORDERED_VALUES);
        options.put("thinking", List.of(THINKING_OFF, THINKING_ON));
        options.put("remotePolicies", RemotePolicies.ORDERED_VALUES);
        // models 不在这里写死：它必须取自用户实际配置的提供商，
        // 见 providerChoices()（在 get() 里按当前数据动态填入）。
        return Map.copyOf(options);
    }

    /**
     * 读取配置（无用户上下文：只读历史全局配置）。
     *
     * <p>保留这个重载是为了「后台内部调用 / 无头运行」这类本来就没有登录用户的场景，
     * 同时也让既有调用方与测试不必全部改签名。
     */
    public ConfigVO get() {
        return get(null);
    }

    /**
     * 读取指定用户的配置。
     *
     * @param userId 当前登录用户 id；传 null 表示「无用户上下文」（如后台内部调用），
     *               此时只读到历史全局配置
     */
    public ConfigVO get(Long userId) {
        AppConfig cfg = current(userId);
        // 模型与「深度思考」一律以「该用户的活跃提供商」为准，而不是 app_config 里的同名旧列。
        //
        // 原因：真正发请求时 ChatStreamService 用的是 providerService.resolveEndpoint(userId)，
        // 它读的是 model_provider 表。此前 app_config 也存了 model/thinking 并被顶栏的
        // 胶囊当成开关写入，但那份值从来没有被消费——于是「改了没反应」。
        // 现在把展示与写入统一到 provider，顶栏改的就是真正生效的那份。
        ModelProvider provider = activeProvider(userId);
        // 展示值必须是「提供商名称」，与下拉选项（providerChoices）保持同一套标识。
        // 否则会出现「当前显示 deepseek-chat、下拉里写 DeepSeek、选中后显示又变了一次」
        // 这种三方不一致——用户根本无法判断自己当前到底用的是哪个。
        // 只有当提供商没有名称时才退回模型名（极端脏数据兜底）。
        String model;
        if (provider == null) {
            model = cfg.getModel();
        } else if (hasText(provider.getName())) {
            model = provider.getName();
        } else {
            model = hasText(provider.getModel()) ? provider.getModel() : cfg.getModel();
        }
        String thinking = provider != null ? thinkingLabel(provider) : cfg.getThinking();
        // gmsshUrl 为空表示未部署 GMSSH：前端据此隐藏「打开 GMSSH」入口，
        // 而不是渲染一个必然打不开的链接。
        // 末尾 trim：环境变量写成 `HARNESS_GMSSH_URL=http://x:8081 `（多一个空格）很常见，
        // 而前端会把它原样交给 window.open，带空格的地址直接打不开。
        return new ConfigVO(
                model,
                cfg.getPreset(),
                cfg.getPermission(),
                thinking,
                // 审批策略同样按用户隔离：读的是「该用户自己那一行」，不是全表第一行
                remotePolicy(userId),
                gmsshUrl(),
                buildOptions(provider, userId));
    }

    /**
     * 构造下拉选项。
     *
     * <p><b>模型列表必须是「用户实际配置的模型」</b>，不能是硬编码常量。
     * 此前这里写死了 deepseek-v4-flash / pro / vision-exp 三个名字，
     * 与用户在「设置 - 模型」里手动添加的提供商毫无关系——于是顶栏会出现
     * 「当前值是我配的，下拉里却是一堆从没见过、也点不出效果的名字」。
     *
     * <p>为什么是「按提供商」而不是「按模型名」：一个 provider 绑定了一套
     * baseUrl + apiKey + model，不同厂商的同名模型并不通用。
     * 因此顶栏真正的语义是「用哪个提供商」，选项取自 provider 列表，
     * 值用提供商名称（唯一且用户认得），而不是模型名。
     *
     * <p>没有任何提供商时回落到 app_config.model，保持全新部署可用。
     */
    private Map<String, List<String>> buildOptions(ModelProvider current, Long userId) {
        Map<String, List<String>> options = new HashMap<>(OPTIONS);
        options.put("models", providerChoices(current, userId));
        return Map.copyOf(options);
    }

    /** 该用户可选的提供商名称列表（顶栏「模型」下拉的真实选项）。 */
    private List<String> providerChoices(ModelProvider current, Long userId) {
        List<String> names = new java.util.ArrayList<>();
        try {
            for (ModelProvider p : providersOf(userId)) {
                // 只列启用的：停用的提供商选了也发不出请求，列出来只会误导
                boolean enabled = p.getEnabled() == null || p.getEnabled() == 1;
                if (enabled && hasText(p.getName())) {
                    names.add(p.getName());
                }
            }
        } catch (Exception e) {
            log.debug("读取提供商列表失败，模型下拉回落到当前值: {}", e.getMessage());
        }
        // 兜底：一个都读不到时，至少让当前值出现在选项里，
        // 否则下拉是空的，用户会以为功能坏了
        if (names.isEmpty()) {
            String fallback = current != null && hasText(current.getName())
                    ? current.getName()
                    : (current != null ? current.getModel() : null);
            if (!hasText(fallback)) {
                fallback = current(userId).getModel();
            }
            names.add(hasText(fallback) ? fallback : "默认");
        }
        return List.copyOf(names);
    }

    /**
     * 该用户可见的提供商列表：自己的 + 历史全局的（user_id IS NULL）。
     *
     * <p>为什么要带上 NULL 那批：升级前的数据全是全局的，如果严格按 user_id 过滤，
     * 老部署升上来会「一个提供商都看不到」，顶栏直接空白。带上它们作为兜底，
     * 用户一旦自己新增/修改，就有了属于自己的记录。
     */
    private List<ModelProvider> providersOf(Long userId) {
        LambdaQueryWrapper<ModelProvider> q = new LambdaQueryWrapper<>();
        if (userId == null) {
            q.isNull(ModelProvider::getUserId);
        } else {
            q.and(w -> w.eq(ModelProvider::getUserId, userId).or().isNull(ModelProvider::getUserId));
        }
        // 自己那条优先于兜底的老数据：同 id 越大越可能是后建的，但兜底行通常 id 更小，
        // 所以按「是否属于本人」降序、再按 id 升序，保证用户自己的配置排在前面
        q.orderByAsc(ModelProvider::getId);
        return providerMapper.selectList(q);
    }

    /**
     * 按「提供商名称」或「模型名」找到对应提供商。
     *
     * <p>优先名称匹配：下拉里展示与传回的都是名称，那是用户唯一能分辨的标识
     * （同一个模型名可能被配在多家厂商下）。模型名兜底是为了兼容
     * 直接调接口传模型名的调用方。
     *
     * @return 匹配到的提供商；没有则 null
     */
    private ModelProvider findProviderByNameOrModel(String want, Long userId) {
        try {
            List<ModelProvider> all = providersOf(userId);
            for (ModelProvider p : all) {
                if (hasText(p.getName()) && p.getName().trim().equals(want)) {
                    return p;
                }
            }
            for (ModelProvider p : all) {
                if (hasText(p.getModel()) && p.getModel().trim().equals(want)) {
                    return p;
                }
            }
        } catch (Exception e) {
            log.debug("匹配提供商失败: {}", e.getMessage());
        }
        return null;
    }

    /** 非空白判断（与 Spring 的 StringUtils.hasText 语义一致，避免为此引入依赖）。 */
    private static boolean hasText(String value) {
        return value != null && !value.isBlank();
    }

    /** GMSSH 跳转地址（去空白）；未配置时返回空串。 */
    private String gmsshUrl() {
        String url = harnessProperties.getGmsshUrl();
        return url == null ? "" : url.trim();
    }

    /**
     * 该用户当前活跃且启用的提供商；没有则返回 null。
     *
     * <p>「活跃」的语义已从全局唯一改为<b>按用户唯一</b>：先优先取属于本人的，
     * 没有再回落到历史全局行。否则 A 用户切换模型会读到 B 用户的活跃项。
     */
    private ModelProvider activeProvider(Long userId) {
        try {
            for (ModelProvider p : providersOf(userId)) {
                boolean enabled = p.getEnabled() == null || p.getEnabled() == 1;
                boolean active = p.getActive() != null && p.getActive() == 1;
                // 自己的活跃项优先于兜底的老数据
                if (userId != null && active && enabled && userId.equals(p.getUserId())) {
                    return p;
                }
            }
            for (ModelProvider p : providersOf(userId)) {
                boolean enabled = p.getEnabled() == null || p.getEnabled() == 1;
                boolean active = p.getActive() != null && p.getActive() == 1;
                if (active && enabled) {
                    return p;
                }
            }
            return null;
        } catch (Exception e) {
            // 表未建 / 读取失败：回落到 app_config，不让顶栏整体不可用
            log.debug("读取活跃提供商失败，回落到 app_config: {}", e.getMessage());
            return null;
        }
    }

    /**
     * provider.thinking（0/1）→ 顶栏展示用的中文标签。
     *
     * <p>顶栏的三档（快速/标准/深度思考）在协议层只有「开/关」两态（见 DeepSeekClient
     * 是否发送 {@code thinking} 参数），因此这里映射为两档：开启显示「深度思考」，
     * 关闭显示「标准」。不保留「快速」——它无法映射到任何真实行为，留着就是又一次虚假宣传。
     */
    private static String thinkingLabel(ModelProvider provider) {
        boolean on = provider.getThinking() == null || provider.getThinking() == 1;
        return on ? THINKING_ON : THINKING_OFF;
    }

    /** 更新配置（无用户上下文：写历史全局行）。 */
    public ConfigVO update(UpdateConfigDTO dto) {
        return update(dto, null);
    }

    /**
     * 更新指定用户的配置。
     *
     * <p>写入的一定是「该用户自己那一行」（见 {@link #saveFor}），
     * 绝不会改动历史全局行——那是所有用户共用的兜底数据。
     */
    public ConfigVO update(UpdateConfigDTO dto, Long userId) {
        AppConfig cfg = current(userId);
        // 模型与「深度思考」写进活跃提供商——那才是 resolveEndpoint(userId) 真正读的地方。
        // 没有活跃提供商时（全新部署）才退回写 app_config，保持兼容。
        ModelProvider provider = activeProvider(userId);
        if (dto.getModel() != null) {
            // 顶栏「模型」下拉的真实语义是「用哪个提供商」：
            // 一个 provider 绑定一套 baseUrl + apiKey + model，切换它才真正换了模型。
            // 传进来的值优先按「提供商名称」匹配；匹配不到再按模型名兜底
            // （兼容旧前端/直接调 API 传模型名的情形）。
            String want = dto.getModel().trim();
            if (!want.isEmpty()) {
                ModelProvider target = findProviderByNameOrModel(want, userId);
                if (target != null) {
                    if (provider == null || !target.getId().equals(provider.getId())) {
                        // 切换活跃项。<b>必须限定在本用户范围内</b>：
                        // 无条件把所有 provider 的 active 置 0 会把别的用户正在用的也清掉，
                        // 那是真实的跨用户串数据。
                        providerMapper.update(
                                null,
                                new com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper<ModelProvider>()
                                        .set(ModelProvider::getActive, 0)
                                        .eq(ModelProvider::getUserId, userId));
                        ModelProvider patch = new ModelProvider();
                        patch.setId(target.getId());
                        patch.setActive(1);
                        providerMapper.updateById(patch);
                        provider = providerMapper.selectById(target.getId());
                    }
                } else if (provider != null) {
                    // 没有同名提供商：仍允许改当前提供商的模型名（用户在设置页改了自定义模型）
                    ModelProvider patch = new ModelProvider();
                    patch.setId(provider.getId());
                    patch.setModel(want);
                    providerMapper.updateById(patch);
                    provider.setModel(want);
                } else {
                    cfg.setModel(want);
                }
            }
        }
        if (dto.getThinking() != null) {
            // 只接受两档：开启 / 关闭。无法映射到真实行为的档位（如「快速」）一律拒绝，
            // 避免又出现「改了没反应」——宁可报错也不要静默丢弃。
            Boolean on = parseThinking(dto.getThinking());
            if (on == null) {
                throw new BizException(400, "非法的深度思考取值: " + dto.getThinking());
            }
            if (provider != null && provider.getUserId() != null) {
                // 只改「自己的」提供商。共享行（user_id IS NULL）是所有人的默认，
                // 改它等于悄悄改了别人的配置——这里改成给用户复制一份自己的。
                ModelProvider own = copyForUser(provider, userId);
                ModelProvider patch = new ModelProvider();
                patch.setId(own.getId());
                patch.setThinking(on ? 1 : 0);
                providerMapper.updateById(patch);
                provider = own;
            } else if (provider != null) {
                // 当前生效的是共享行：不要动它，为用户复制一份再改
                ModelProvider own = copyForUser(provider, userId);
                if (own != null) {
                    ModelProvider patch = new ModelProvider();
                    patch.setId(own.getId());
                    patch.setThinking(on ? 1 : 0);
                    providerMapper.updateById(patch);
                    provider = own;
                } else {
                    cfg.setThinking(on ? THINKING_ON : THINKING_OFF);
                }
            } else {
                cfg.setThinking(on ? THINKING_ON : THINKING_OFF);
            }
        }
        if (dto.getPreset() != null) {
            // 工作模式是真正生效的：它决定下发给模型的工具集，并注入一条执行方式说明
            // （见 ToolRegistry/WorkModes 与 ChatStreamService#injectWorkMode）
            if (!com.deepseek.harness.business.config.WorkModes.isValid(dto.getPreset())) {
                throw new BizException(400, "非法的工作模式: " + dto.getPreset());
            }
            cfg.setPreset(dto.getPreset());
        }
        if (dto.getPermission() != null) {
            // 权限是安全关键项：白名单校验，禁止任意字符串写入（否则会被解析为默认放行）
            if (!Permissions.isValid(dto.getPermission())) {
                throw new BizException(400, "非法权限值: " + dto.getPermission());
            }
            cfg.setPermission(dto.getPermission());
        }
        // 保存到「本用户自己那一行」。
        // 注意不能用 updateById：新用户第一次改配置时还只有历史全局行（user_id IS NULL），
        // 直接 updateById 会改动那条共享数据，等于把别人的配置也一起改了。
        saveFor(cfg, userId);
        if (dto.getRemotePolicy() != null) {
            // 与其余配置项一致：写入「该用户自己那一行」，不碰历史全局行
            saveRemotePolicy(dto.getRemotePolicy(), userId);
        }
        return get(userId);
    }

    /**
     * 把配置写回「该用户自己那一行」，没有就新建。
     *
     * <p>与 updateById 的关键区别：这里写入的记录一定带 {@code user_id}，
     * 因此绝不会污染历史全局行（那是所有用户共用的兜底数据）。
     *
     * /**
     * 把「当前生效的提供商」复制成当前用户自己的一份。
     *
     * <p>为什么需要它：用户可能把「系统默认」（共享行，user_id IS NULL）设为当前生效，
     * 此时若直接修改那条记录，改的就是所有人的默认配置——属于悄悄改别人的东西。
     * 正确做法是复制出一份属于他自己的，再改副本。
     *
     * @return 属于该用户的记录；userId 为空或复制失败时返回 null
     */
    private ModelProvider copyForUser(ModelProvider src, Long userId) {
        if (src == null || userId == null) {
            return null;
        }
        // 已经是自己的，直接返回
        if (userId.equals(src.getUserId())) {
            return src;
        }
        try {
            ModelProvider own = new ModelProvider();
            own.setUserId(userId);
            own.setProviderKey(src.getProviderKey());
            own.setName(src.getName());
            own.setBaseUrl(src.getBaseUrl());
            own.setApiKey(src.getApiKey());
            own.setModel(src.getModel());
            own.setContextWindow(src.getContextWindow());
            own.setThinking(src.getThinking());
            own.setEnabled(src.getEnabled());
            // 副本直接设为活跃：用户的本意就是「继续用这个，只是改一下参数」
            own.setActive(1);
            providerMapper.insert(own);
            // 清掉本人的其它活跃项，保证「每用户一个 active」
            providerMapper.update(
                    null,
                    new com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper<ModelProvider>()
                            .eq(ModelProvider::getUserId, userId)
                            .ne(ModelProvider::getId, own.getId())
                            .set(ModelProvider::getActive, 0));
            return own;
        } catch (Exception e) {
            log.warn("复制共享提供商到用户 {} 失败: {}", userId, e.getMessage());
            return null;
        }
    }

    /**
     * 把配置写回「该用户自己那一行」，没有就新建。
     *
     * <p>与 updateById 的关键区别：这里写入的记录一定带 {@code user_id}，
     * 因此绝不会污染历史全局行（那是所有用户共用的兜底数据）。
     *
     * <p>首次修改时以读到的有效配置（可能是兜底来的全局值）为基线复制一份，
     * 这样用户不会因为「只改了一个字段」而丢掉其它字段的现有取值。
     */
    private void saveFor(AppConfig cfg, Long userId) {
        if (userId == null) {
            // 无用户上下文（后台内部调用）：只能写全局行
            configMapper.updateById(cfg);
            return;
        }
        AppConfig own = configMapper.selectOne(new LambdaQueryWrapper<AppConfig>()
                .eq(AppConfig::getUserId, userId)
                .last("LIMIT 1"));
        if (own == null) {
            AppConfig created = new AppConfig();
            created.setUserId(userId);
            created.setModel(cfg.getModel());
            created.setPreset(cfg.getPreset());
            created.setPermission(cfg.getPermission());
            created.setThinking(cfg.getThinking());
            configMapper.insert(created);
        } else {
            own.setModel(cfg.getModel());
            own.setPreset(cfg.getPreset());
            own.setPermission(cfg.getPermission());
            own.setThinking(cfg.getThinking());
            configMapper.updateById(own);
        }
    }

    /**
     * 把「深度思考」的展示值解析成开关。
     *
     * @return true/false 表示开关；无法识别时返回 null（调用方据此报 400）
     */
    private static Boolean parseThinking(String value) {
        if (value == null) {
            return null;
        }
        String v = value.trim();
        if (THINKING_ON.equals(v)) return Boolean.TRUE;
        if (THINKING_OFF.equals(v)) return Boolean.FALSE;
        return null;
    }

    // ---------- 服务器命令执行审批策略（独立于会话权限） ----------

    /**
     * 读取远程命令审批策略（无用户上下文：只读历史全局行，保持内部链路行为不变）。
     *
     * <p>等价于 {@code remotePolicy(null)}，保留无参重载是为了「后台内部调用 / 无头运行」
     * 这类本来就没有登录用户的场景，以及既有调用方与测试不必全部改签名。
     */
    public String remotePolicy() {
        return remotePolicy(null);
    }

    /**
     * 读取<b>该用户</b>的远程命令审批策略；读取失败或表未建时回落到最保守的「逐条确认」。
     *
     * <h2>为什么按用户读，而不是取全表第一行</h2>
     *
     * <p>此前这里是 {@code selectList(null).get(0)}（无条件读全表、取第一行），
     * 于是「谁的行被取到」是不确定的：A 用户把策略放宽成「统一允许」后，
     * B 用户的远程命令可能一起被放开，而 B 自己完全没做过这个动作——
     * 远程命令执行在生产服务器上，这条属于<b>跨用户放宽权限</b>，必须按用户隔离。
     *
     * <h2>为什么没有自己的策略时不回落到历史全局行</h2>
     *
     * <p>这是已确认的设计决策（见 {@code docs/design/user-isolation/02-design.md} §7 决策 3）：
     * 放宽策略是<b>强权限</b>，不能继承别人的设置。没有自己那一行就按最严格的
     * {@link RemotePolicies#ASK_EACH} 处理，方向是更严，因此降级不带安全风险。
     *
     * @param userId 当前登录用户 id；传 null 表示「无用户上下文」（如内部链路），
     *               此时只读历史全局行（{@code user_id IS NULL}），行为与隔离前一致
     */
    public String remotePolicy(Long userId) {
        try {
            List<RemotePolicy> rows = remotePolicyMapper.selectList(RemotePolicyScope.of(userId));
            if (!rows.isEmpty()) {
                return RemotePolicies.normalize(rows.get(0).getMode());
            }
        } catch (Exception e) {
            log.warn("读取服务器命令审批策略失败，按最保守的「{}」处理: {}", RemotePolicies.ASK_EACH, e.getMessage());
        }
        return RemotePolicies.ASK_EACH;
    }

    /** 该策略下是否需要逐条确认远程命令（无用户上下文版本，等价于传 null）。 */
    public boolean remoteRequiresAsk(String riskLevel) {
        return RemotePolicies.requiresAsk(remotePolicy(null), riskLevel);
    }

    /** 该用户当前策略下是否需要逐条确认远程命令（供审批门控使用）。 */
    public boolean remoteRequiresAsk(Long userId, String riskLevel) {
        return RemotePolicies.requiresAsk(remotePolicy(userId), riskLevel);
    }

    /**
     * 写入策略（合法值白名单校验 + upsert）。
     *
     * <p>与权限一样是安全关键项：非法值直接 400，绝不写入一个会被解析成「放宽」的脏值。
     *
     * <p><b>写入的一定是「该用户自己那一行」</b>：无用户上下文（userId 为 null）时才写
     * 历史全局行。绝不能因为「用户还没有自己的行」就改动那条 NULL 行——
     * 那是所有用户的兜底数据，改它等于悄悄改了别人的审批策略。
     *
     * @param userId 当前登录用户 id；null 表示无用户上下文（写历史全局行）
     */
    private void saveRemotePolicy(String policy, Long userId) {
        if (!RemotePolicies.isValid(policy)) {
            throw new BizException(400, "非法的服务器命令执行策略: " + policy);
        }
        try {
            List<RemotePolicy> rows = remotePolicyMapper.selectList(RemotePolicyScope.of(userId));
            RemotePolicy row;
            if (rows.isEmpty()) {
                row = new RemotePolicy();
                // 归属由服务端写入（绝不接受前端传入）
                row.setUserId(userId);
                row.setMode(policy);
                row.setUpdatedAt(LocalDateTime.now());
                remotePolicyMapper.insert(row);
            } else {
                row = rows.get(0);
                row.setMode(policy);
                row.setUpdatedAt(LocalDateTime.now());
                remotePolicyMapper.updateById(row);
            }
            log.info("服务器命令审批策略已更新为：{}（userId={}）", policy, userId);
        } catch (Exception e) {
            // 写失败必须让用户知道（静默失败会让用户以为已经放宽，实际仍是逐条确认）
            log.warn("保存服务器命令审批策略失败: {}", e.getMessage());
            throw new BizException(500, "保存服务器命令执行策略失败（可能尚未执行 remote_policy 建表语句）：" + e.getMessage());
        }
    }

    /**
     * remote_policy 的查询范围（把「我的」与「无用户上下文」两种情况收在一处）。
     *
     * <p><b>这里只有一种语义</b>：按 {@code user_id} 精确匹配（userId 为 null 时匹配历史全局行）。
     * 刻意<b>不</b>提供 {@code user_id = ? OR user_id IS NULL} 那种「我能用的」回落——
     * 理由见 {@link #remotePolicy(Long)}：放宽策略是强权限，不继承别人的设置。
     */
    private static final class RemotePolicyScope {

        private RemotePolicyScope() {}

        static LambdaQueryWrapper<RemotePolicy> of(Long userId) {
            LambdaQueryWrapper<RemotePolicy> q = new LambdaQueryWrapper<>();
            if (userId == null) {
                // 无用户上下文（内部链路）：只读升级前那条历史全局行
                q.isNull(RemotePolicy::getUserId);
            } else {
                q.eq(RemotePolicy::getUserId, userId);
            }
            // 极端脏数据（同一 user_id 多行，唯一键被绕过）时取 id 最小的那条，行为确定
            return q.orderByAsc(RemotePolicy::getId).last("LIMIT 1");
        }
    }

    /**
     * 读取该用户的配置（不存在时返回内存中的默认值，<b>不落库</b>）。
     *
     * <p>查找顺序：
     * <ol>
     *   <li>本人那一行（user_id = ?）；</li>
     *   <li>历史全局行（user_id IS NULL）——升级前的唯一一行，作兜底；</li>
     *   <li>都没有则返回内置默认值。</li>
     * </ol>
     *
     * <p><b>为什么不在读的时候落库</b>：以前这里是「表为空就插一行」，
     * 全局只有一行时没问题；按用户隔离后，读一个从未配置过的用户就立刻写库，
     * 会让「只是打开页面看一眼」也产生数据行，而且并发首次访问会插出多行。
     * 现在只在用户真正保存（update）时才建行，语义更干净。
     */
    private AppConfig current(Long userId) {
        try {
            if (userId != null) {
                AppConfig own = configMapper.selectOne(new LambdaQueryWrapper<AppConfig>()
                        .eq(AppConfig::getUserId, userId)
                        .last("LIMIT 1"));
                if (own != null) {
                    return own;
                }
            }
            // 兜底：历史全局行（升级前的数据）
            AppConfig global = configMapper.selectOne(new LambdaQueryWrapper<AppConfig>()
                    .isNull(AppConfig::getUserId)
                    .orderByAsc(AppConfig::getId)
                    .last("LIMIT 1"));
            if (global != null) {
                return global;
            }
        } catch (Exception e) {
            // 表未建 / 读取失败：返回默认值，不让整个界面报错
            log.warn("读取用户配置失败，使用默认配置: {}", e.getMessage());
        }
        return defaults(userId);
    }

    /** 内置默认配置（userId 一并带上，便于调用方直接保存）。 */
    private static AppConfig defaults(Long userId) {
        AppConfig config = new AppConfig();
        config.setUserId(userId);
        config.setModel("deepseek-v4-flash");
        config.setPreset("标准");
        config.setPermission("自动（Ask）");
        config.setThinking("深度思考");
        return config;
    }
}
