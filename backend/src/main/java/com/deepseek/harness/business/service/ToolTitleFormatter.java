package com.deepseek.harness.business.service;

import com.deepseek.harness.business.tool.BuiltinWorkflowTool;
import com.deepseek.harness.business.tool.FunctionalTestTool;
import com.deepseek.harness.business.tool.GitCommitCheckTool;
import com.deepseek.harness.business.tool.RecognizeImageTool;
import com.deepseek.harness.business.tool.SecurityScanTool;
import com.deepseek.harness.business.tool.UnitTestTool;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.function.Function;

/**
 * 工具卡的标题生成（「读取 package.json」「执行 npm test」这类给人看的一句话）。
 *
 * <p><b>为什么抽出来</b>：这段逻辑约 90 行、包含十几个分支的参数提取与一个 switch，
 * 全部是「解析 JSON 参数 → 拼中文短句」的纯计算，与流式对话主流程毫无关系。
 * 混在 {@code ChatStreamService} 里既难读也难测——它其实是整个项目里最值得单测的
 * 一段展示逻辑（输入是一段任意 JSON，输出是一句中文）。
 *
 * <p><b>为什么失败要静默</b>：标题只是展示用的。模型给的 arguments 可能是
 * 半截 JSON（流式截断）、类型不符、或压根不是对象；任何情况下都只能退化成一个
 * 兜底文案，绝不能因为「标题拼不出来」让工具调用失败。
 */
public final class ToolTitleFormatter {

    /** run_command 命令在标题里的最大展示长度。 */
    private static final int MAX_COMMAND_CHARS = 40;

    /** 文件名的最大展示长度。 */
    private static final int MAX_NAME_CHARS = 60;

    private ToolTitleFormatter() {}

    /**
     * 生成工具卡标题。
     *
     * @param name 工具名
     * @param arguments 模型给的原始参数 JSON（可为空/非法）
     * @param objectMapper 用于解析参数
     * @param isMcpTool 该工具是否来自 MCP Server
     * @param mcpDisplayName MCP 工具的展示名（非 MCP 工具可传 null）
     * @return 一句中文标题；参数解析失败时退化为「工具名 + 无参数」的形式
     */
    public static String format(
            String name,
            String arguments,
            ObjectMapper objectMapper,
            boolean isMcpTool,
            Function<String, String> mcpDisplayName) {
        if (isMcpTool) {
            return "调用 MCP 工具 " + (mcpDisplayName == null ? name : mcpDisplayName.apply(name));
        }
        String shortArgs = shortArgsOf(arguments, objectMapper);
        return switch (name) {
            case "read_file" -> "读取 " + shortArgs;
            case "list_files" -> "列出目录 " + shortArgs;
            case "search_files" -> "搜索 " + shortArgs;
            case "glob_files" -> "查找文件 " + shortArgs;
            case "file_info" -> "查看文件信息 " + shortArgs;
            case "edit_file" -> "修改 " + shortArgs;
            case "write_file" -> "写入 " + shortArgs;
            case "edit_lines" -> "按行编辑 " + shortArgs;
            case "apply_patch" -> "批量修改（" + countEdits(arguments, objectMapper) + " 处）";
            case "move_path" -> "移动 " + shortArgs;
            case "delete_path" -> "删除 " + shortArgs;
            case "create_directory" -> "创建目录 " + shortArgs;
            case "run_command" -> "执行 " + shortArgs;
            case "git_status" -> "查看 git 状态";
            case "git_diff" -> "查看 git 改动";
            case "git_log" -> "查看 git 历史";
            case "todo_write" -> "更新任务清单";
            case SecurityScanTool.NAME -> "安全检查 " + shortArgs;
            case GitCommitCheckTool.NAME -> "提交前检查";
            case UnitTestTool.NAME -> "执行单元测试";
            case FunctionalTestTool.NAME -> "执行功能测试";
            case BuiltinWorkflowTool.NAME -> "查询内置能力";
            case "process_status" -> shortArgs.isEmpty() ? "查询后台进程列表" : "查询后台进程 " + shortArgs;
            case "process_stop" -> "停止后台进程 " + shortArgs;
            case "session_info" -> "查询会话信息";
            case RecognizeImageTool.NAME -> "识别图片 " + shortArgs;
            default -> name;
        };
    }

    /**
     * 从参数 JSON 里挑一个「最能说明这次操作对象」的字段做短摘要。
     *
     * <p>字段优先级是按各工具的语义排的：文件类用 path，命令类用 command（截断），
     * 进程类用 pid，搜索类用 keyword/pattern，移动类用 from → to。
     * 一个都对不上时返回空串，调用方拼出来的标题就是「执行 」这类——可接受，
     * 因为此时模型给的是非典型参数，没有更好的信息可用。
     */
    private static String shortArgsOf(String arguments, ObjectMapper objectMapper) {
        if (arguments == null || arguments.isBlank()) {
            return "";
        }
        try {
            JsonNode node = objectMapper.readTree(arguments);
            if (node == null || !node.isObject()) {
                return "";
            }
            if (node.has("path")) {
                return node.get("path").asText();
            }
            if (node.has("command")) {
                return truncate(node.get("command").asText(), MAX_COMMAND_CHARS);
            }
            if (node.has("pid")) {
                return "pid " + node.get("pid").asText();
            }
            if (node.has("keyword")) {
                return "「" + node.get("keyword").asText() + "」";
            }
            if (node.has("pattern")) {
                return "「" + node.get("pattern").asText() + "」";
            }
            if (node.has("from")) {
                return node.get("from").asText() + " → " + node.path("to").asText("");
            }
            if (node.has("commands")) {
                JsonNode commands = node.get("commands");
                return commands.isArray() ? "共 " + commands.size() + " 条命令" : "";
            }
            if (node.has("action")) {
                // 后台进程操作：真正有信息量的是它作用在哪个 pid 上
                return node.path("id").asText("");
            }
            if (node.has("images")) {
                JsonNode images = node.get("images");
                if (images.isArray() && !images.isEmpty()) {
                    return images.size() > 1
                            ? "共 " + images.size() + " 张"
                            : imageLabel(images.get(0).asText(""));
                }
            }
        } catch (Exception ignored) {
            // arguments 可能是流式截断的半截 JSON：标题退化即可，不影响工具执行
        }
        return "";
    }

    /**
     * 图片参数的展示标签。
     *
     * <p>data URL 只显示「内联图片」：base64 动辄几十万字符，塞进标题会把工具卡撑爆，
     * 也会让前端每次都渲染一大段无意义文本。
     */
    public static String imageLabel(String image) {
        if (image == null || image.isBlank()) {
            return "";
        }
        String value = image.trim();
        if (value.startsWith("data:")) {
            return "内联图片";
        }
        int slash = Math.max(value.lastIndexOf('/'), value.lastIndexOf('\\'));
        String name = slash >= 0 ? value.substring(slash + 1) : value;
        return truncate(name, MAX_NAME_CHARS);
    }

    /** apply_patch 的编辑条数（解析失败时返回 0）。 */
    public static int countEdits(String arguments, ObjectMapper objectMapper) {
        if (arguments == null || arguments.isBlank()) {
            return 0;
        }
        try {
            JsonNode node = objectMapper.readTree(arguments).get("edits");
            return node != null && node.isArray() ? node.size() : 0;
        } catch (Exception e) {
            return 0;
        }
    }

    private static String truncate(String value, int max) {
        if (value == null) {
            return "";
        }
        return value.length() > max ? value.substring(0, max) + "…" : value;
    }
}
