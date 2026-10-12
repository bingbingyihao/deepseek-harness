package com.deepseek.harness.business.tool;

import com.deepseek.harness.business.config.HarnessProperties;
import com.fasterxml.jackson.databind.JsonNode;
import java.util.Map;
import org.springframework.stereotype.Component;

/**
 * 写操作工具：执行功能测试（端到端 / 接口 / 冒烟验证）。
 *
 * <p>与 {@link UnitTestTool} 的区别：单元测试通常是项目里的固定命令，而功能测试<b>天然需要用户指定</b>
 * 「验证哪些功能点」——所以本工具以 {@code commands}（多条验证命令，顺序执行）为主入口，
 * 自动识别仅作为兜底。这样既能把一批验证一次跑完，也避免模型猜一个通用命令空跑。
 *
 * <p>同样归 {@code CAP_WRITE}：功能测试会真实改动数据/环境，Ask 权限下需用户批准。
 */
@Component
public class FunctionalTestTool implements Tool {

    public static final String NAME = "functional_test";

    private final HarnessProperties harnessProperties;

    public FunctionalTestTool(HarnessProperties harnessProperties) {
        this.harnessProperties = harnessProperties;
    }

    @Override
    public String name() {
        return NAME;
    }

    @Override
    public String description() {
        return "执行功能测试/端到端验证：把一批「验证命令」按顺序跑完并汇总结果（每条给出状态、耗时与输出），"
                + "适合验证接口是否返回预期、脚本是否跑通、页面/服务是否可用。"
                + "用 commands 传多条命令（如 curl 打接口、npm run e2e、自定义冒烟脚本）；"
                + "未传时按项目类型尝试识别（Maven/Gradle/npm/pytest/go 等，识别不到会提示你显式指定）。"
                + "需要先启动服务时：先用 run_command(background=true) 起服务、process_status 确认就绪，再调用本工具，"
                + "测完用 process_stop 收尾。用户要求「功能测试/验证功能是否可用」时，或你完成需要实际跑起来才能验证的改动时可自行触发。";
    }

    @Override
    public String capability() {
        return ToolRegistry.CAP_WRITE;
    }

    @Override
    public Map<String, Object> parameters() {
        return Map.of(
                "type",
                "object",
                "properties",
                Map.ofEntries(
                        Map.entry(
                                "commands",
                                Map.of(
                                        "type",
                                        "array",
                                        "description",
                                        "要顺序执行的验证命令列表（最多 " + TestCommandSupport.MAX_COMMANDS + " 条）；建议先说明每条命令验证哪个功能点",
                                        "items",
                                        Map.of("type", "string"))),
                        Map.entry("command", Map.of("type", "string", "description", "单条命令的简写（与 commands 二选一）")),
                        Map.entry("path", Map.of("type", "string", "description", "在哪个子目录下执行（相对工作区根目录），缺省为工作区根目录")),
                        Map.entry(
                                "timeout_seconds",
                                Map.of(
                                        "type",
                                        "integer",
                                        "description",
                                        "单条命令超时秒数（默认 " + TestCommandSupport.DEFAULT_TIMEOUT_SEC + "，最大 "
                                                + TestCommandSupport.MAX_TIMEOUT_SEC + "）"))),
                "additionalProperties",
                false);
    }

    @Override
    public ToolResult execute(ToolContext ctx, JsonNode args) {
        return TestTools.runTests(ctx, args, harnessProperties, "functional", NAME);
    }
}
