package com.deepseek.harness.business.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.deepseek.harness.business.tool.ToolRegistry;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * 自动补全（生成 README / 挑工具）里那些「不该依赖 AI 状态」的纯逻辑。
 *
 * <h2>守的是什么</h2>
 *
 * <p>这条链路有一个特别容易出事的地方：<b>模型返回的工具名必须逐字与注册表核对</b>。
 * 模型完全可能编出一个不存在的名字（{@code read_doc} 之类），
 * 直接写进 {@code allowed_tools} 会变成「保存成功、运行期该工具不给模型」的静默失效——
 * 界面上完全看不出来，只有聊天时发现 Agent 笨得莫名其妙。
 *
 * <p>另外两件小事也一并锁住：
 * <ul>
 *   <li>对话正文要按上限截断（否则一次转出会把整段长对话塞给模型，又慢又贵）；</li>
 *   <li>提示词里要真的带上工具清单（这是模型判断该挑什么的前提）。</li>
 * </ul>
 *
 * <p>不测「模型真的回什么」——那需要打网络，属于集成测试范畴。
 */
class AgentBootstrapServiceTest {

    private AgentBootstrapService service;

    @BeforeEach
    void setUp() {
        ToolRegistry registry = mock(ToolRegistry.class);
        when(registry.names()).thenReturn(List.of("read_file", "write_file", "run_command", "list_files"));
        service = new AgentBootstrapService(mock(AgentWorkspaceService.class), registry);
    }

    // ------------------------------------------------------------------
    // 工具名核对：最关键的一道防线
    // ------------------------------------------------------------------

    @Test
    void 模型编造的工具名被丢弃() {
        List<String> picked = service.sanitizeToolNames("read_doc\ninvent_tool\nhack_the_planet");

        assertEquals(List.of(), picked, "全是编造的名字，应当一个都不留");
    }

    @Test
    void 只保留真实存在的工具名且按注册表顺序输出() {
        // 模型输出顺序与注册表相反，结果应当按注册表顺序（保证可复现）
        List<String> picked = service.sanitizeToolNames("run_command\nread_file\nfake_tool");

        assertEquals(List.of("read_file", "run_command"), picked);
    }

    @Test
    void 容忍项目符号与编号等常见噪音() {
        String raw =
                """
                推荐工具：
                - `read_file`：读取文件
                1. write_file —— 写入
                2) list_files
                """;

        List<String> picked = service.sanitizeToolNames(raw);

        assertEquals(List.of("read_file", "write_file", "list_files"), picked);
    }

    @Test
    void 空输入返回空列表而不是抛异常() {
        assertEquals(List.of(), service.sanitizeToolNames(null));
        assertEquals(List.of(), service.sanitizeToolNames(""));
        assertEquals(List.of(), service.sanitizeToolNames("   "));
    }

    @Test
    void 重复出现的工具名只保留一次() {
        List<String> picked = service.sanitizeToolNames("read_file\nread_file\nread_file");

        assertEquals(List.of("read_file"), picked);
    }

    @Test
    void 建议数量有上限() {
        // 注册表里有 4 个，全列出来也不会超过上限，这里验证「不会把没提的也算上」
        List<String> picked = service.sanitizeToolNames("read_file");

        assertEquals(1, picked.size());
    }

    // ------------------------------------------------------------------
    // 对话正文裁剪
    // ------------------------------------------------------------------

    @Test
    void 短对话原样保留() {
        assertEquals("你好\n助手：在的", service.trimTranscript("  你好\n助手：在的  "));
    }

    @Test
    void 超长对话被截断并带标记() {
        String huge = "长".repeat(20000);

        String trimmed = service.trimTranscript(huge);

        assertTrue(trimmed.contains("已截断"), "应有截断标记");
        assertTrue(trimmed.length() < 20000, "长度应受约束，实际：" + trimmed.length());
    }

    @Test
    void 空对话返回空串而不是null() {
        assertEquals("", service.trimTranscript(null));
        assertEquals("", service.trimTranscript(""));
    }

    // ------------------------------------------------------------------
    // 提示词内容
    // ------------------------------------------------------------------

    @Test
    void README提示词带上Agent名称与工具清单() {
        String prompt = service.buildReadmePrompt("会议纪要助手", "用户：帮我整理纪要", List.of("read_file", "write_file"));

        assertTrue(prompt.contains("会议纪要助手"));
        assertTrue(prompt.contains("read_file"), "必须列出可选工具，否则模型无从选择");
        assertTrue(prompt.contains("write_file"));
        // 明确要求「只能从清单里选」，这是防编造的第一道提示层约束
        assertTrue(prompt.contains("不要编造") || prompt.contains("只能从清单"));
    }

    @Test
    void 挑工具提示词要求只输出工具名() {
        String prompt = service.buildToolPickPrompt("助手", "内容", List.of("read_file"));

        assertTrue(prompt.contains("只输出工具名"), "要求纯文本输出，便于解析");
        assertTrue(prompt.contains("宁少勿多"), "应体现「克制」的取向");
    }

    @Test
    void Agent名称为空时提示词不出现null字样() {
        String prompt = service.buildReadmePrompt(null, "内容", List.of());

        assertFalse(prompt.contains("null"));
        assertTrue(prompt.contains("未命名"));
    }
}
