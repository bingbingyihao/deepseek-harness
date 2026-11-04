package com.deepseek.harness.business.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.deepseek.harness.business.config.HarnessProperties;
import com.deepseek.harness.business.config.Permissions;
import com.deepseek.harness.business.config.RemotePolicies;
import com.deepseek.harness.business.dao.ConfigMapper;
import com.deepseek.harness.business.dao.RemotePolicyMapper;
import com.deepseek.harness.business.pojo.dto.UpdateConfigDTO;
import com.deepseek.harness.business.pojo.entity.AppConfig;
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
        options.put("presets", List.of("标准", "PTC", "极简", "创造"));
        options.put("permissions", Permissions.ORDERED_VALUES);
        options.put("thinking", List.of("快速", "标准", "深度思考"));
        options.put("remotePolicies", RemotePolicies.ORDERED_VALUES);
        return Map.copyOf(options);
    }

    public ConfigVO get() {
        AppConfig cfg = current();
        // gmsshUrl 为空表示未部署 GMSSH：前端据此隐藏「打开 GMSSH」入口，
        // 而不是渲染一个必然打不开的链接。
        // 末尾 trim：环境变量写成 `HARNESS_GMSSH_URL=http://x:8081 `（多一个空格）很常见，
        // 而前端会把它原样交给 window.open，带空格的地址直接打不开。
        return new ConfigVO(
                cfg.getModel(),
                cfg.getPreset(),
                cfg.getPermission(),
                cfg.getThinking(),
                remotePolicy(),
                gmsshUrl(),
                OPTIONS);
    }

    /** GMSSH 跳转地址（去空白）；未配置时返回空串。 */
    private String gmsshUrl() {
        String url = harnessProperties.getGmsshUrl();
        return url == null ? "" : url.trim();
    }

    public ConfigVO update(UpdateConfigDTO dto) {
        AppConfig cfg = current();
        if (dto.getModel() != null) cfg.setModel(dto.getModel());
        if (dto.getPreset() != null) cfg.setPreset(dto.getPreset());
        if (dto.getPermission() != null) {
            // 权限是安全关键项：白名单校验，禁止任意字符串写入（否则会被解析为默认放行）
            if (!Permissions.isValid(dto.getPermission())) {
                throw new BizException(400, "非法权限值: " + dto.getPermission());
            }
            cfg.setPermission(dto.getPermission());
        }
        if (dto.getThinking() != null) cfg.setThinking(dto.getThinking());
        configMapper.updateById(cfg);
        if (dto.getRemotePolicy() != null) {
            saveRemotePolicy(dto.getRemotePolicy());
        }
        return get();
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
