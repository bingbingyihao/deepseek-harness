package com.deepseek.harness.business.tool;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.deepseek.harness.business.service.VisionConfigService;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * 图片识别工具（recognize_image）的注册与权限归类测试。
 *
 * <p>该工具属于只读能力：若被误标为 write，会在「自动（Ask）」权限下弹出无意义的审批卡片；
 * 同时它必须保持默认不可用（未在「设置-图片识别」中启用时不下发）。这里不发起真实模型调用，
 * 仅校验元数据、权限类别与参数缺失时的兜底行为。
 */
class RecognizeImageToolTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private final RecognizeImageTool tool = new RecognizeImageTool(null);

    @Test
    void 工具名与schema符合注册表要求() {
        assertEquals("recognize_image", tool.name());
        assertNotNull(tool.description());
        assertTrue(tool.description().contains("审核") || tool.description().contains("识别"), tool.description());
        Map<String, Object> params = tool.parameters();
        assertEquals("object", params.get("type"));
        assertNotNull(params.get("properties"));
        assertEquals(List.of("images"), params.get("required"));
    }

    @Test
    void 归为只读类别因而只读权限可用() {
        assertEquals(ToolRegistry.CAP_READ, tool.capability());
    }

    @Test
    void 参数缺失时返回错误而不抛异常() throws Exception {
        // 未传 images（或传空数组）时应给出可读错误，便于模型自我纠正
        JsonNode empty = MAPPER.readTree("{}");
        ToolResult noArgs = tool.execute(null, empty);
        assertFalse(noArgs.ok());
        assertTrue(noArgs.content().contains("images"), noArgs.content());

        ToolResult emptyList = tool.execute(null, MAPPER.readTree("{\"images\":[]}"));
        assertFalse(emptyList.ok());
        assertTrue(emptyList.content().contains("images"), emptyList.content());
    }

    /** 内置多模态预设必须包含千问 VL，且 baseUrl / model 可用。 */
    @Test
    void 预设包含千问VL且字段完整() {
        VisionConfigService service = new VisionConfigService(null);
        List<Map<String, Object>> presets = service.presets();
        assertFalse(presets.isEmpty());
        boolean hasQwenVl =
                presets.stream().anyMatch(p -> String.valueOf(p.get("model")).startsWith("qwen-vl"));
        assertTrue(hasQwenVl, "预设应包含 qwen-vl 系列模型: " + presets);
        for (Map<String, Object> preset : presets) {
            assertNotNull(preset.get("key"));
            assertNotNull(preset.get("name"));
        }
    }
}
