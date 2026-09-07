package com.deepseek.harness.business.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.deepseek.harness.business.config.Permissions;
import com.deepseek.harness.business.dao.ConfigMapper;
import com.deepseek.harness.business.pojo.dto.UpdateConfigDTO;
import com.deepseek.harness.business.pojo.entity.AppConfig;
import com.deepseek.harness.business.pojo.vo.ConfigVO;
import com.deepseek.harness.common.BizException;
import java.util.List;
import java.util.Map;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

/** 应用配置服务（当前只维护一行全局配置）。 */
@Service
@RequiredArgsConstructor
public class ConfigService {

    private final ConfigMapper configMapper;

    /** 配置项的可选值（当前为代码常量，后续可改造为配置表）。 */
    private static final Map<String, List<String>> OPTIONS = Map.of(
            "models", List.of("deepseek-v4-flash", "deepseek-v4-pro", "deepseek-v4-flash-vision-exp"),
            "presets", List.of("标准", "PTC", "极简", "创造"),
            "permissions", Permissions.ORDERED_VALUES,
            "thinking", List.of("快速", "标准", "深度思考"));

    public ConfigVO get() {
        AppConfig cfg = current();
        return new ConfigVO(cfg.getModel(), cfg.getPreset(), cfg.getPermission(), cfg.getThinking(), OPTIONS);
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
        return get();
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
