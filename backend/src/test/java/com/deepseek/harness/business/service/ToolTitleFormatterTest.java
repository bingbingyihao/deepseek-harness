package com.deepseek.harness.business.service;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * 工具卡标题生成的单测。
 *
 * <p>这段逻辑此前埋在 {@code ChatStreamService}（两千余行、依赖十几个 Bean）里，
 * 除了整体跑对话之外没有办法验证它。抽成纯函数后，这里可以直接拿「一段 JSON」验「一句中文」——
 * 而它恰好是最容易出错的一段：输入是模型生成的任意 JSON，字段缺失、类型不符、
 * 半截截断都必须能降级出一句可读的标题，而不是把工具卡渲染成空白或抛异常。
 */
class ToolTitleFormatterTest {

    private final ObjectMapper objectMapper = new ObjectMapper();

    private String title(String name, String arguments) {
        return ToolTitleFormatter.format(name, arguments, objectMapper, false, null);
    }

    @Test
    @DisplayName("文件类工具用 path 作为标题参数")
    void 文件类工具展示路径() {
        assertThat(title("read_file", "{\"path\":\"src/main/App.java\"}")).isEqualTo("读取 src/main/App.java");
        assertThat(title("write_file", "{\"path\":\"a.md\",\"content\":\"x\"}")).isEqualTo("写入 a.md");
        assertThat(title("delete_path", "{\"path\":\"tmp\"}")).isEqualTo("删除 tmp");
    }

    @Test
    @DisplayName("命令类工具展示截断后的命令")
    void 命令类工具截断展示() {
        assertThat(title("run_command", "{\"command\":\"npm test\"}")).isEqualTo("执行 npm test");
        // 超过 40 字符要截断：完整命令可能很长，会把工具卡标题撑成两行
        String longCmd = "a".repeat(60);
        String got = title("run_command", "{\"command\":\"" + longCmd + "\"}");
        assertThat(got).startsWith("执行 ").endsWith("…");
        assertThat(got.length()).isLessThan(longCmd.length());
    }

    @Test
    @DisplayName("搜索类工具用「」包住关键词")
    void 搜索类工具展示关键词() {
        assertThat(title("search_files", "{\"keyword\":\"TODO\"}")).isEqualTo("搜索 「TODO」");
        assertThat(title("glob_files", "{\"pattern\":\"**/*.java\"}")).isEqualTo("查找文件 「**/*.java」");
    }

    @Test
    @DisplayName("进程类工具展示 pid")
    void 进程类工具展示pid() {
        assertThat(title("process_stop", "{\"pid\":1234}")).isEqualTo("停止后台进程 pid 1234");
        // 没有 pid 时 process_status 显示列表语义，而不是「查询后台进程 」
        assertThat(title("process_status", "{}")).isEqualTo("查询后台进程列表");
    }

    @Test
    @DisplayName("move_path 展示 from → to")
    void 移动工具展示起止路径() {
        assertThat(title("move_path", "{\"from\":\"a.txt\",\"to\":\"b.txt\"}")).isEqualTo("移动 a.txt → b.txt");
    }

    @Test
    @DisplayName("apply_patch 展示编辑条数")
    void 批量修改展示条数() {
        String args = "{\"edits\":[{\"path\":\"a\"},{\"path\":\"b\"},{\"path\":\"c\"}]}";
        assertThat(title("apply_patch", args)).isEqualTo("批量修改（3 处）");
    }

    @Test
    @DisplayName("无参工具不需要参数也能给出标题")
    void 无参工具() {
        assertThat(title("git_status", "{}")).isEqualTo("查看 git 状态");
        assertThat(title("todo_write", "{}")).isEqualTo("更新任务清单");
        assertThat(title("session_info", "{}")).isEqualTo("查询会话信息");
    }

    @Test
    @DisplayName("参数非法或截断时退化为无参标题，绝不抛异常")
    void 非法参数降级() {
        // 流式截断产生的半截 JSON：这是真实会发生的情况
        assertThat(title("read_file", "{\"path\":\"a")).isEqualTo("读取 ");
        assertThat(title("read_file", "")).isEqualTo("读取 ");
        assertThat(title("read_file", null)).isEqualTo("读取 ");
        // 不是对象而是数组/标量
        assertThat(title("read_file", "[1,2,3]")).isEqualTo("读取 ");
        assertThat(title("read_file", "\"just a string\"")).isEqualTo("读取 ");
    }

    @Test
    @DisplayName("未知工具名原样作为标题")
    void 未知工具原样返回() {
        assertThat(title("some_future_tool", "{\"path\":\"x\"}")).isEqualTo("some_future_tool");
    }

    @Test
    @DisplayName("MCP 工具走专门的标题前缀")
    void mcp工具() {
        String got = ToolTitleFormatter.format("mcp__foo__bar", "{}", objectMapper, true, name -> "foo/bar");
        assertThat(got).isEqualTo("调用 MCP 工具 foo/bar");
    }

    @Test
    @DisplayName("图片参数：data URL 不展示原始 base64")
    void 图片标签() {
        // base64 可能有几十万字符，绝不能塞进标题
        assertThat(ToolTitleFormatter.imageLabel("data:image/png;base64,AAAA")).isEqualTo("内联图片");
        assertThat(ToolTitleFormatter.imageLabel("a/b/shot.png")).isEqualTo("shot.png");
        assertThat(ToolTitleFormatter.imageLabel("C:\\tmp\\shot.png")).isEqualTo("shot.png");
        assertThat(ToolTitleFormatter.imageLabel("")).isEmpty();
        assertThat(ToolTitleFormatter.imageLabel(null)).isEmpty();
    }

    @Test
    @DisplayName("多张图片展示张数，单张展示文件名")
    void 多图与单图() {
        assertThat(title("recognize_image", "{\"images\":[\"a.png\",\"b.png\",\"c.png\"]}"))
                .isEqualTo("识别图片 共 3 张");
        assertThat(title("recognize_image", "{\"images\":[\"dir/only.png\"]}")).isEqualTo("识别图片 only.png");
    }

    @Test
    @DisplayName("countEdits 对非法输入返回 0")
    void 编辑条数容错() {
        assertThat(ToolTitleFormatter.countEdits(null, objectMapper)).isZero();
        assertThat(ToolTitleFormatter.countEdits("", objectMapper)).isZero();
        assertThat(ToolTitleFormatter.countEdits("not json", objectMapper)).isZero();
        assertThat(ToolTitleFormatter.countEdits("{\"edits\":\"not-array\"}", objectMapper))
                .isZero();
    }
}
