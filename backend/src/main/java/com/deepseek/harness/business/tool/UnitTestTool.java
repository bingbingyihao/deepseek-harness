package com.deepseek.harness.business.tool;

import com.deepseek.harness.business.config.HarnessProperties;
import com.fasterxml.jackson.databind.JsonNode;
import java.util.Map;
import org.springframework.stereotype.Component;

/**
 * 写操作工具：执行单元测试。
 *
 * <p>会真实拉起构建/测试进程（可能改动物化产物、缓存与测试数据库），故归 {@code CAP_WRITE}：
 * 「自动（Ask）」权限下需用户批准后执行，与 {@code run_command} 的安全级别保持一致。
 *
 * <p>命令来源优先级：显式 {@code command} &gt; 按工作区文件自动识别的测试命令。
 * 识别失败时明确告知可用 {@code command} 覆盖，而不是硬跑一条必然失败的命令。
 */
@Component
public class UnitTestTool implements Tool {

    public static final String NAME = "unit_test";

    private final HarnessProperties harnessProperties;

    public UnitTestTool(HarnessProperties harnessProperties) {
        this.harnessProperties = harnessProperties;
    }

    @Override
    public String name() {
        return NAME;
    }

    @Override
    public String description() {
        return "执行工作区的单元测试：自动识别项目类型（Maven mvn test / Gradle / npm run test / pytest / go test / "
                + "cargo test / dotnet test）并运行，返回退出码、耗时与输出摘要（含失败用例与断言差异）。"
                + "用户要求「跑单测」时，或你改了实现代码需要验证没有破坏既有行为时可自行触发。"
                + "可用 command 覆盖自动识别的命令（如只跑某个测试类）。";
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
                        Map.entry("command", Map.of("type", "string", "description", "覆盖自动识别的测试命令（缺省按项目类型自动推断）")),
                        Map.entry("path", Map.of("type", "string", "description", "在哪个子目录下执行（相对工作区根目录），缺省为工作区根目录")),
                        Map.entry(
                                "timeout_seconds",
                                Map.of(
                                        "type",
                                        "integer",
                                        "description",
                                        "超时秒数（默认 " + TestCommandSupport.DEFAULT_TIMEOUT_SEC + "，最大 "
                                                + TestCommandSupport.MAX_TIMEOUT_SEC + "）"))),
                "additionalProperties",
                false);
    }

    @Override
    public ToolResult execute(ToolContext ctx, JsonNode args) {
        return TestTools.runTests(ctx, args, harnessProperties, "unit", NAME);
    }
}
