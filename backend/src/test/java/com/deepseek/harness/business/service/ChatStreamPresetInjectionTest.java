package com.deepseek.harness.business.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * 预设（回答风格）→ 系统提示词指令。
 *
 * <p><b>为什么要单测</b>：这条链路此前是完全断的——顶栏的「预设」胶囊写着
 * 标准/PTC/极简/创造，但后端没有任何代码读它，改了没有任何反应。
 * 现在接成了真正的 system 消息注入，必须钉住三件事：
 * <ol>
 *   <li>「标准」不注入任何消息：它是「不加额外指令」的默认行为，
 *       注入空话只会白占 token 并让模型过度关注措辞；</li>
 *   <li>「极简」「创造」注入的内容必须<b>不同</b>，否则等于两个名字一样的效果；</li>
 *   <li>未知值（含已移除的 PTC）返回 null，不注入——
 *       宁可没效果，也不要注入一段语义不明的指令去干扰模型。</li>
 * </ol>
 */
class ChatStreamPresetInjectionTest {

    @Test
    @DisplayName("标准：不注入任何指令")
    void standardInjectsNothing() {
        assertNull(ChatStreamService.presetInstruction(ConfigService.PRESET_STANDARD));
    }

    @Test
    @DisplayName("null / 空串 / 未知值（含已移除的 PTC）：不注入")
    void unknownInjectsNothing() {
        assertNull(ChatStreamService.presetInstruction(null));
        assertNull(ChatStreamService.presetInstruction(""));
        assertNull(ChatStreamService.presetInstruction("   "));
        assertNull(ChatStreamService.presetInstruction("PTC"), "PTC 已移除，不该再有对应指令");
        assertNull(ChatStreamService.presetInstruction("随便写的"));
    }

    @Test
    @DisplayName("极简：注入简短回答要求")
    void briefInjectsInstruction() {
        String text = ChatStreamService.presetInstruction(ConfigService.PRESET_BRIEF);
        assertNotNull(text, "极简必须注入内容，否则顶栏这个选项等于没用");
        assertTrue(text.contains("简短"), "极简的指令应明确要求简短: " + text);
        assertTrue(text.contains("先给结论"), "极简应要求先给结论: " + text);
    }

    @Test
    @DisplayName("创造：注入发散要求，且与极简不同")
    void creativeInjectsInstruction() {
        String creative = ChatStreamService.presetInstruction(ConfigService.PRESET_CREATIVE);
        String brief = ChatStreamService.presetInstruction(ConfigService.PRESET_BRIEF);
        assertNotNull(creative, "创造必须注入内容");
        assertTrue(creative.contains("发散"), "创造应要求发散: " + creative);
        assertTrue(!creative.equals(brief), "两个预设的指令必须不同，否则等于重复选项");
    }

    @Test
    @DisplayName("预设选项收敛为三个，不再包含 PTC")
    void presetLabelsAreTrimmed() {
        List<String> labels = ConfigService.PRESET_LABELS;
        assertEquals(3, labels.size(), "只保留能明确定义为指令的档位");
        assertTrue(labels.contains(ConfigService.PRESET_STANDARD));
        assertTrue(labels.contains(ConfigService.PRESET_BRIEF));
        assertTrue(labels.contains(ConfigService.PRESET_CREATIVE));
        assertTrue(!labels.contains("PTC"), "PTC 无公开语义、后端也从未消费，留着会让人以为有用");
    }

    @Test
    @DisplayName("depth 两档：只有「标准」「深度思考」，不再有无法生效的「快速」")
    void thinkingHasOnlyTwoStates() {
        assertEquals(ConfigService.THINKING_OFF, "标准");
        assertEquals(ConfigService.THINKING_ON, "深度思考");
    }
}
