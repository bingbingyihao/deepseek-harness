package com.deepseek.harness.business.tool;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.deepseek.harness.business.pojo.entity.AgentMemory;
import com.deepseek.harness.business.service.MemoryService;
import com.deepseek.harness.common.BizException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * 记忆写读工具的元数据、权限归类与边界行为测试。
 *
 * <p>两个关键约束：
 * <ul>
 *   <li>{@code memory_save} 必须是<b>写类</b>：它改变后续所有对话的系统提示，
 *       若被误标为只读/信息类，就会绕过 Ask 审批静默写入（比「改文件」的影响面更大）；</li>
 *   <li>{@code memory_search} 是只读，且只读权限下也应对模型可用（查询历史偏好不需要写权限）。</li>
 * </ul>
 */
class MemoryToolsTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private MemorySaveTool saveTool(MemoryService service) {
        return new MemorySaveTool(service);
    }

    private MemorySearchTool searchTool(MemoryService service) {
        return new MemorySearchTool(service);
    }

    private JsonNode json(String text) throws Exception {
        return MAPPER.readTree(text);
    }

    // ---- memory_save ----

    @Test
    void 保存工具归为写类以确保走审批() {
        MemorySaveTool tool = saveTool(mock(MemoryService.class));

        assertEquals("memory_save", tool.name());
        // 必须走 Ask 审批：记忆会长期改变模型行为
        assertEquals(ToolRegistry.CAP_WRITE, tool.capability());
        assertNotNull(tool.description());
    }

    @Test
    void 保存工具schema可用且声明了分类() throws Exception {
        MemorySaveTool tool = saveTool(mock(MemoryService.class));

        Map<String, Object> params = tool.parameters();
        assertEquals("object", params.get("type"));
        assertEquals(List.of("items"), params.get("required"));
        assertNotNull(params.get("properties"));
    }

    @Test
    void 保存工具的审批预览逐条展示将记录的内容() throws Exception {
        MemorySaveTool tool = saveTool(mock(MemoryService.class));

        String preview = tool.preview(
                null,
                json("{\"items\":[{\"content\":\"偏好使用 pnpm\",\"category\":\"tool\"},"
                        + "{\"content\":\"注释用中文\",\"category\":\"preference\"}]}"));

        assertNotNull(preview);
        assertTrue(preview.contains("偏好使用 pnpm"), preview);
        assertTrue(preview.contains("注释用中文"), preview);
        // 预览必须让用户看懂「这是长期生效的」
        assertTrue(preview.contains("每次对话"), preview);
    }

    @Test
    void 保存工具在参数缺失或为空时返回错误而不抛异常() throws Exception {
        MemorySaveTool tool = saveTool(mock(MemoryService.class));

        assertFalse(tool.execute(null, json("{}")).ok());
        assertFalse(tool.execute(null, json("{\"items\":[]}")).ok());
    }

    @Test
    void 单次记录条数超限时拒绝() throws Exception {
        MemorySaveTool tool = saveTool(mock(MemoryService.class));
        JsonNode args = json(
                "{\"items\":[{\"content\":\"a\"},{\"content\":\"b\"}," + "{\"content\":\"c\"},{\"content\":\"d\"}]}");

        ToolResult result = tool.execute(null, args);

        assertFalse(result.ok());
        assertTrue(result.content().contains("最多"), result.content());
    }

    @Test
    void 保存时把当前会话作为来源一并写入() throws Exception {
        MemoryService service = mock(MemoryService.class);
        when(service.remember(any(), any(), any(), any())).thenReturn("已记录记忆：偏好使用 pnpm");
        MemorySaveTool tool = saveTool(service);

        ToolResult result =
                tool.execute(new ToolContext(null, 42L, null), json("{\"items\":[{\"content\":\"偏好使用 pnpm\"}]}"));

        assertTrue(result.ok(), result.content());
        // 来源会话 id 用于页面「跳回核查这条记忆从哪来」
        verify(service).remember(eq("偏好使用 pnpm"), any(), eq(42L), any());
        assertTrue(result.content().contains("已记录记忆"), result.content());
    }

    @Test
    void 单条校验失败不吞掉_回传原因让模型可自我修正() throws Exception {
        MemoryService service = mock(MemoryService.class);
        when(service.remember(any(), any(), any(), any())).thenThrow(new BizException(400, "记忆内容疑似包含密钥/口令等敏感信息，已拒绝记录"));
        MemorySaveTool tool = saveTool(service);

        ToolResult result =
                tool.execute(new ToolContext(null, 1L, null), json("{\"items\":[{\"content\":\"key=abc\"}]}"));

        // 工具整体仍返回 ok（一条失败不影响其余），但内容里必须带上失败原因
        assertTrue(result.content().contains("记录失败"), result.content());
        assertTrue(result.content().contains("敏感信息"), result.content());
    }

    // ---- memory_search ----

    @Test
    void 检索工具归为只读因而只读权限可用() {
        MemorySearchTool tool = searchTool(mock(MemoryService.class));

        assertEquals("memory_search", tool.name());
        assertEquals(ToolRegistry.CAP_READ, tool.capability());
    }

    @Test
    void 检索结果带上冲突提示() {
        MemoryService service = mock(MemoryService.class);
        AgentMemory memory = new AgentMemory();
        memory.setContent("偏好使用 pnpm");
        memory.setCategory("tool");
        memory.setHits(3);
        memory.setEnabled(1);
        when(service.search(any(), any())).thenReturn(List.of(memory));

        ToolResult result = searchTool(service).execute(null, MAPPER.createObjectNode());

        assertTrue(result.ok());
        assertTrue(result.content().contains("偏好使用 pnpm"), result.content());
        // 检索结果同样要声明优先级，避免模型把它当成规则
        assertTrue(result.content().contains("以当前要求为准"), result.content());
    }

    @Test
    void 无记忆时给出可读提示而不是空结果() {
        MemoryService service = mock(MemoryService.class);
        when(service.search(any(), any())).thenReturn(List.of());

        ToolResult result = searchTool(service).execute(null, MAPPER.createObjectNode());

        assertTrue(result.ok());
        assertTrue(result.content().contains("还没有记录"), result.content());
    }

    @Test
    void 停用的记忆在检索结果中标注说明() {
        MemoryService service = mock(MemoryService.class);
        AgentMemory memory = new AgentMemory();
        memory.setContent("旧偏好");
        memory.setCategory("habit");
        memory.setHits(1);
        memory.setEnabled(0);
        when(service.search(any(), any())).thenReturn(List.of(memory));

        ToolResult result = searchTool(service).execute(null, MAPPER.createObjectNode());

        assertTrue(result.content().contains("已停用"), result.content());
    }

    @Test
    void 检索不写入任何内容() {
        MemoryService service = mock(MemoryService.class);
        when(service.search(any(), any())).thenReturn(List.of());

        searchTool(service).execute(null, MAPPER.createObjectNode());

        verify(service, never()).remember(any(), any(), any(), any());
    }
}
