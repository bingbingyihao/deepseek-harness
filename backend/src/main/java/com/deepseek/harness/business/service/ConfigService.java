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
    private static final Map<String, List<String>> OPTIONS = buildOptions();

    private static Map<String, List<String>> buildOptions() {
        Map<String, List<String>> options = new HashMap<>();
        options.put("models", List.of("deepseek-v4-flash", "deepseek-v4-pro", "deepseek-v4-flash-vision-exp"));
        options.put("presets", PRESET_LABELS);
        options.put("permissions", Permissions.ORDERED_VALUES);
        options.put("thinking", List.of(THINKING_OFF, THINKING_ON));
        options.put("remotePolicies", RemotePolicies.ORDERED_VALUES);
        return Map.copyOf(options);
    }

    public ConfigVO get() {
        AppConfig cfg = current();
        // 模型与「深度思考」一律以「当前活跃提供商」为准，而不是 app_config 里的同名旧列。
        //
        // 原因：真正发请求时 ChatStreamService 用的是 providerService.resolveEndpoint()，
        // 它读的是 model_provider 表。此前 app_config 也存了 model/thinking 并被顶栏的
        // 胶囊当成开关写入，但那份值从来没有被消费——于是「改了没反应」。
        // 现在把展示与写入统一到 provider，顶栏改的就是真正生效的那份。
        //
        // 没有任何活跃提供商时（全新部署、provider 表为空）回落到 app_config，
        // 这样界面不至于显示空白，也保持升级前的行为。
        ModelProvider provider = activeProvider();
        String model = provider != null && hasText(provider.getModel()) ? provider.getModel() : cfg.getModel();
        String thinking = provider != null ? thinkingLabel(provider) : cfg.getThinking();
        // gmsshUrl 为空表示未部署 GMSSH：前端据此隐藏「打开 GMSSH」入口，
        // 而不是渲染一个必然打不开的链接。
        // 末尾 trim：环境变量写成 `HARNESS_GMSSH_URL=http://x:8081 `（多一个空格）很常见，
        // 而前端会把它原样交给 window.open，带空格的地址直接打不开。
        return new ConfigVO(model, cfg.getPreset(), cfg.getPermission(), thinking, remotePolicy(), gmsshUrl(), OPTIONS);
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

    /** 当前活跃且启用的提供商；没有则返回 null。 */
    private ModelProvider activeProvider() {
        try {
            return providerMapper.selectOne(new LambdaQueryWrapper<ModelProvider>()
                    .eq(ModelProvider::getActive, 1)
                    .eq(ModelProvider::getEnabled, 1)
                    .last("LIMIT 1"));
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

    public ConfigVO update(UpdateConfigDTO dto) {
        AppConfig cfg = current();
        // 模型与「深度思考」写进活跃提供商——那才是 resolveEndpoint() 真正读的地方。
        // 没有活跃提供商时（全新部署）才退回写 app_config，保持兼容。
        ModelProvider provider = activeProvider();
        if (dto.getModel() != null) {
            String model = dto.getModel().trim();
            if (!model.isEmpty()) {
                if (provider != null) {
                    ModelProvider patch = new ModelProvider();
                    patch.setId(provider.getId());
                    patch.setModel(model);
                    providerMapper.updateById(patch);
                    provider.setModel(model);
                } else {
                    cfg.setModel(model);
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
            if (provider != null) {
                ModelProvider patch = new ModelProvider();
                patch.setId(provider.getId());
                patch.setThinking(on ? 1 : 0);
                providerMapper.updateById(patch);
                provider.setThinking(on ? 1 : 0);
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
        configMapper.updateById(cfg);
        if (dto.getRemotePolicy() != null) {
            saveRemotePolicy(dto.getRemotePolicy());
        }
        return get();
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
     * 读取远程命令审批策略；读取失败或表未建时回落到最保守的「逐条确认」。
     *
     * <p>为什么不在这里抛异常：这是对话顶栏与设置页都要读的配置项，
     * 为了一个「还没执行建表语句」的增量功能让整个设置页/对话界面报错是不划算的；
     * 回落方向是<b>更严</b>（逐条确认），所以降级不会带来安全风险。
     */
    public String remotePolicy() {
        try {
            List<RemotePolicy> rows = remotePolicyMapper.selectList(null);
            if (!rows.isEmpty()) {
                return RemotePolicies.normalize(rows.get(0).getMode());
            }
        } catch (Exception e) {
            log.warn("读取服务器命令审批策略失败，按最保守的「{}」处理: {}", RemotePolicies.ASK_EACH, e.getMessage());
        }
        return RemotePolicies.ASK_EACH;
    }

    /** 该策略下是否需要逐条确认远程命令（供 ChatStreamService 的审批门控使用）。 */
    public boolean remoteRequiresAsk(String riskLevel) {
        return RemotePolicies.requiresAsk(remotePolicy(), riskLevel);
    }

    /**
     * 写入策略（合法值白名单校验 + upsert）。
     *
     * <p>与权限一样是安全关键项：非法值直接 400，绝不写入一个会被解析成「放宽」的脏值。
     */
    private void saveRemotePolicy(String policy) {
        if (!RemotePolicies.isValid(policy)) {
            throw new BizException(400, "非法的服务器命令执行策略: " + policy);
        }
        try {
            List<RemotePolicy> rows = remotePolicyMapper.selectList(null);
            RemotePolicy row;
            if (rows.isEmpty()) {
                row = new RemotePolicy();
                row.setMode(policy);
                row.setUpdatedAt(LocalDateTime.now());
                remotePolicyMapper.insert(row);
            } else {
                row = rows.get(0);
                row.setMode(policy);
                row.setUpdatedAt(LocalDateTime.now());
                remotePolicyMapper.updateById(row);
            }
            log.info("服务器命令执行策略已更新为：{}", policy);
        } catch (Exception e) {
            // 写失败必须让用户知道（静默失败会让用户以为已经放宽，实际仍是逐条确认）
            log.warn("保存服务器命令审批策略失败: {}", e.getMessage());
            throw new BizException(500, "保存服务器命令执行策略失败（可能尚未执行 remote_policy 建表语句）：" + e.getMessage());
        }
    }

    /**
     * 读取全局配置；首次访问时若表为空则自动创建一行默认配置
     * （种子数据已移除，配置行由应用自行维护）。
     */
    private AppConfig current() {
        List<AppConfig> list =
                configMapper.selectList(new LambdaQueryWrapper<AppConfig>().orderByAsc(AppConfig::getId));
        if (!list.isEmpty()) {
            return list.get(0);
        }
        AppConfig config = new AppConfig();
        config.setModel("deepseek-v4-flash");
        config.setPreset("标准");
        config.setPermission("自动（Ask）");
        config.setThinking("深度思考");
        configMapper.insert(config);
        return config;
    }
}
