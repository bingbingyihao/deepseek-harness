package com.deepseek.harness.business.tool;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.deepseek.harness.business.config.HarnessProperties;
import com.deepseek.harness.business.service.MemoryService;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;
import org.junit.jupiter.api.Test;

/**
 * 工具注册表集成测试：确认新增工具都能被 {@link ToolRegistry} 收集并按权限正确下发。
 *
 * <p>Spring 通过「收集全部 {@link Tool} Bean」注册工具，因此新增工具若漏加 {@code @Component}，
 * 单元测试仍会通过、但运行时模型完全看不到该工具——这个「静默失效」必须由集成层面的断言兜住。
 */
class ToolRegistryIntegrationTest {

    /** 模拟 Spring 注入的全部内置工具（新增工具务必在此登记）。 */
    private List<Tool> allBeans() {
        HarnessProperties properties = new HarnessProperties();
        MemoryService memoryService = new MemoryService(null);
        return List.of(
                new SessionInfoTool(null, null),
                new TodoWriteTool(),
                new ListFilesTool(),
                new ReadFileTool(),
                new SearchFilesTool(),
                new GlobFilesTool(),
                new FileInfoTool(),
                new RecognizeImageTool(null),
                new GitStatusTool(properties),
                new GitDiffTool(properties),
                new GitLogTool(properties),
                new SecurityScanTool(),
                new GitCommitCheckTool(properties),
                new UnitTestTool(properties),
                new MemorySaveTool(memoryService),
                new MemorySearchTool(memoryService),
                new FunctionalTestTool(properties),
                new BuiltinWorkflowTool(),
                new WriteFileTool(),
                new EditFileTool(),
                new EditLinesTool(),
                new ApplyPatchTool(),
                new MovePathTool(),
                new DeletePathTool(),
                new CreateDirectoryTool());
    }

    @Test
    void 全部内置功能都有承载工具() {
        Set<String> names = allBeans().stream().map(Tool::name).collect(Collectors.toSet());
        for (BuiltinWorkflows.Workflow workflow : BuiltinWorkflows.all()) {
            if (workflow.hasDedicatedTool()) {
                assertTrue(
                        names.contains(workflow.tool()), "功能 " + workflow.id() + " 声明的工具 " + workflow.tool() + " 未被注册");
            }
        }
        // 六个核心能力对应的工具都要在
        assertTrue(names.contains("security_scan"));
        assertTrue(names.contains("unit_test"));
        assertTrue(names.contains("functional_test"));
        assertTrue(names.contains("git_commit_check"));
    }

    @Test
    void 新增工具在只读与全部允许下发的差异符合预期() {
        ToolRegistry registry = new ToolRegistry(allBeans());

        Set<String> readOnlyNames = names(registry, "只读");
        assertTrue(readOnlyNames.contains("security_scan"));
        assertTrue(readOnlyNames.contains("git_commit_check"));
        assertTrue(readOnlyNames.contains("builtin_workflow"));
        assertTrue(!readOnlyNames.contains("unit_test"));
        assertTrue(!readOnlyNames.contains("functional_test"));

        Set<String> allNames = names(registry, "全部允许");
        assertTrue(allNames.contains("unit_test"));
        assertTrue(allNames.contains("functional_test"));
        assertTrue(allNames.containsAll(readOnlyNames), "全部允许应包含只读能看到的一切");
        // 记忆读写工具的权限归类：检索在只读权限即可用；写入属写类，必须走 Ask 审批
        assertTrue(readOnlyNames.contains("memory_search"), "只读权限应可检索记忆");
        assertTrue(!readOnlyNames.contains("memory_save"), "记忆写入属写类，不应在只读权限下发给模型");
        assertTrue(allNames.contains("memory_save"));
    }

    private Set<String> names(ToolRegistry registry, String permission) {
        return registry
                .definitions(com.deepseek.harness.business.config.Permissions.capabilitiesFor(permission))
                .stream()
                .map(def ->
                        ((java.util.Map<?, ?>) def.get("function")).get("name").toString())
                .collect(Collectors.toSet());
    }

    @Test
    void 每个工具都提供合法的OpenAI定义() {
        ToolRegistry registry = new ToolRegistry(allBeans());
        List<java.util.Map<String, Object>> defs =
                registry.definitions(com.deepseek.harness.business.config.Permissions.capabilitiesFor("全部允许"));
        assertEquals(allBeans().size(), defs.size());
        for (java.util.Map<String, Object> def : defs) {
            assertEquals("function", def.get("type"));
            java.util.Map<?, ?> fn = (java.util.Map<?, ?>) def.get("function");
            assertNotNull(fn.get("name"));
            assertNotNull(fn.get("description"));
            assertNotNull(fn.get("parameters"));
        }
    }
}
