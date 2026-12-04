package com.deepseek.harness.business.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.deepseek.harness.business.config.HarnessProperties;
import com.deepseek.harness.business.dao.ConfigMapper;
import com.deepseek.harness.business.dao.RemotePolicyMapper;
import com.deepseek.harness.business.pojo.entity.AppConfig;
import com.deepseek.harness.business.pojo.vo.ConfigVO;
import java.util.List;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * {@link ConfigService} 暴露给前端的 GMSSH 地址测试。
 *
 * <p>这条链路决定「打开 GMSSH」按钮出不出现：前端只看 {@code gmsshUrl} 是否为空。
 * 如果这里把空值「顺手」补成默认地址，所有没部署 GMSSH 的用户都会看到一个必然
 * 打不开的按钮 —— 所以两个方向都钉住：空就是空，有值就原样透传。
 */
class ConfigServiceGmsshUrlTest {

    /** 构造一个只依赖桩对象的 ConfigService（不连库）。 */
    private ConfigService service(String gmsshUrl) {
        ConfigMapper configMapper = org.mockito.Mockito.mock(ConfigMapper.class);
        AppConfig cfg = new AppConfig();
        cfg.setModel("deepseek-v4-flash");
        cfg.setPreset("标准");
        cfg.setPermission("自动（Ask）");
        cfg.setThinking("深度思考");
        org.mockito.Mockito.when(configMapper.selectList(org.mockito.ArgumentMatchers.any()))
                .thenReturn(List.of(cfg));

        // remotePolicyMapper 返回空表 -> remotePolicy() 回落到最保守的「逐条确认」
        RemotePolicyMapper policyMapper = org.mockito.Mockito.mock(RemotePolicyMapper.class);
        org.mockito.Mockito.when(policyMapper.selectList(org.mockito.ArgumentMatchers.any()))
                .thenReturn(List.of());

        HarnessProperties props = new HarnessProperties();
        props.setGmsshUrl(gmsshUrl);
        // 本测试只关心 gmsshUrl 的取值，与模型来源无关：
        // 让 providerMapper 返回 null（没有活跃提供商），
        // 于是 model/thinking 回落到上面配置的 app_config，断言不受本次改动影响。
        com.deepseek.harness.business.dao.ModelProviderMapper providerMapper =
                org.mockito.Mockito.mock(com.deepseek.harness.business.dao.ModelProviderMapper.class);
        org.mockito.Mockito.when(providerMapper.selectOne(org.mockito.ArgumentMatchers.any()))
                .thenReturn(null);
        return new ConfigService(configMapper, policyMapper, props, providerMapper);
    }

    @Test
    @DisplayName("未配置 GMSSH 时 gmsshUrl 为空串（前端据此隐藏入口）")
    void emptyWhenNotConfigured() {
        ConfigVO vo = service("").get();
        // 默认值必须是空串而不是 null：前端 el 用 v-if="gmsshUrl" 判空，null 也能判空，
        // 但明确给空串可以让接口契约更清晰（序列化后是 ""，不是缺字段）
        assertEquals("", vo.getGmsshUrl());
    }

    @Test
    @DisplayName("配置了 GMSSH 时原样透传地址（不加工、不补斜杠）")
    void passThroughConfiguredUrl() {
        String url = "http://192.168.1.10:8081";
        ConfigVO vo = service(url).get();
        assertEquals(url, vo.getGmsshUrl());
        // 同时确认既有配置项没被新字段挤掉
        assertEquals("deepseek-v4-flash", vo.getModel());
        assertTrue(vo.getOptions().containsKey("models"));
    }

    @Test
    @DisplayName("地址两端的空白会被裁掉（环境变量里多打空格很常见）")
    void trimsSurroundingWhitespace() {
        // 前端把这个值直接交给 window.open，带空格会被浏览器当成非法 URL
        ConfigVO vo = service("  http://127.0.0.1:8081 \r\n").get();
        assertEquals("http://127.0.0.1:8081", vo.getGmsshUrl());
    }

    @Test
    @DisplayName("只有空白字符时按未配置处理（不能显示一个空链接的按钮）")
    void blankTreatedAsAbsent() {
        ConfigVO vo = service("   ").get();
        assertEquals("", vo.getGmsshUrl());
    }
}
