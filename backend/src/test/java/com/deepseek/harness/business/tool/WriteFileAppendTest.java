package com.deepseek.harness.business.tool;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * write_file 分段追加行为测试。
 *
 * <p>分段追加是「大文件写入不再中断」的正向解法：与其让模型一次塞几十 KB 内容、
 * 再由后端艰难截断，不如让它分多次写，内容完整且每轮都轻。
 */
class WriteFileAppendTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    @TempDir
    Path tempDir;

    private final WriteFileTool tool = new WriteFileTool();

    private ToolContext ctx() {
        return new ToolContext(tempDir, 1L, null);
    }

    private JsonNode json(String raw) throws Exception {
        return MAPPER.readTree(raw);
    }

    private String read(String rel) throws Exception {
        return Files.readString(tempDir.resolve(rel), StandardCharsets.UTF_8);
    }

    @Test
    void 分段追加拼接出完整内容() throws Exception {
        assertTrue(tool.execute(ctx(), json("{\"path\":\"big.txt\",\"content\":\"第一段\\n\"}"))
                .ok());
        assertTrue(tool.execute(ctx(), json("{\"path\":\"big.txt\",\"content\":\"第二段\\n\",\"append\":true}"))
                .ok());
        assertTrue(tool.execute(ctx(), json("{\"path\":\"big.txt\",\"content\":\"第三段\\n\",\"append\":true}"))
                .ok());

        assertEquals("第一段\n第二段\n第三段\n", read("big.txt"));
    }

    @Test
    void 追加不自动补换行() throws Exception {
        tool.execute(ctx(), json("{\"path\":\"cat.txt\",\"content\":\"abc\"}"));
        tool.execute(ctx(), json("{\"path\":\"cat.txt\",\"content\":\"def\",\"append\":true}"));
        assertEquals("abcdef", read("cat.txt"), "跨段拼接时不应替模型插入换行");
    }

    /** 首次就用 append 也要能建文件：省掉「先写空文件再追加」的多余往返。 */
    @Test
    void 目标不存在时追加等同于新建() throws Exception {
        ToolResult result = tool.execute(ctx(), json("{\"path\":\"new.txt\",\"content\":\"内容\",\"append\":true}"));
        assertTrue(result.ok(), result.content());
        assertTrue(result.content().contains("已创建"), result.content());
        assertEquals("内容", read("new.txt"));
    }

    @Test
    void 追加会保留原有内容() throws Exception {
        Files.writeString(tempDir.resolve("keep.txt"), "原有内容\n", StandardCharsets.UTF_8);
        tool.execute(ctx(), json("{\"path\":\"keep.txt\",\"content\":\"追加内容\",\"append\":true}"));
        assertEquals("原有内容\n追加内容", read("keep.txt"));
    }

    /** append 与 overwrite 同传时以 append 为准，避免模型误清空已写入的分段。 */
    @Test
    void append优先于overwrite() throws Exception {
        Files.writeString(tempDir.resolve("both.txt"), "已有", StandardCharsets.UTF_8);
        ToolResult result = tool.execute(
                ctx(), json("{\"path\":\"both.txt\",\"content\":\"+新增\",\"append\":true,\"overwrite\":true}"));
        assertTrue(result.ok(), result.content());
        assertEquals("已有+新增", read("both.txt"));
    }

    @Test
    void 追加后超上限被拒绝且原文件不变() throws Exception {
        // 文件已达 1MB 上限，任何追加都会被拒绝
        Files.writeString(tempDir.resolve("max.txt"), "x".repeat(1_048_576), StandardCharsets.UTF_8);
        ToolResult result = tool.execute(ctx(), json("{\"path\":\"max.txt\",\"content\":\"more\",\"append\":true}"));
        assertFalse(result.ok());
        assertTrue(result.content().contains("上限"), result.content());
        // 原文件保持不变
        assertEquals(1_048_576, Files.size(tempDir.resolve("max.txt")));
    }

    @Test
    void 已存在且未指定append或overwrite时提示两种出路() throws Exception {
        Files.writeString(tempDir.resolve("exist.txt"), "old", StandardCharsets.UTF_8);
        ToolResult result = tool.execute(ctx(), json("{\"path\":\"exist.txt\",\"content\":\"new\"}"));
        assertFalse(result.ok());
        assertTrue(result.content().contains("overwrite=true"), result.content());
        assertTrue(result.content().contains("append=true"), result.content());
    }

    @Test
    void 大内容返回分段建议() throws Exception {
        String big = "a".repeat(40 * 1024); // 超过 32KB 提示阈值
        ToolResult result = tool.execute(ctx(), json("{\"path\":\"hint.txt\",\"content\":\"" + big + "\"}"));
        assertTrue(result.ok(), result.content());
        assertTrue(result.content().contains("append=true"), "大内容应提示改用分段追加：" + result.content());
    }

    @Test
    void 小内容不打扰() throws Exception {
        ToolResult result = tool.execute(ctx(), json("{\"path\":\"small.txt\",\"content\":\"小内容\"}"));
        assertTrue(result.ok());
        assertFalse(result.content().contains("提示："), result.content());
    }

    @Test
    void 追加模式的预览展示接续结果() throws Exception {
        Files.writeString(tempDir.resolve("p.txt"), "line1\n", StandardCharsets.UTF_8);
        String preview = tool.preview(ctx(), json("{\"path\":\"p.txt\",\"content\":\"line2\\n\",\"append\":true}"));
        assertNotNull(preview);
        assertTrue(preview.contains("追加"), preview);
        assertTrue(preview.contains("+ line2"), preview);
    }

    @Test
    void 追加模式不修改文件() throws Exception {
        Files.writeString(tempDir.resolve("ro.txt"), "original", StandardCharsets.UTF_8);
        tool.preview(ctx(), json("{\"path\":\"ro.txt\",\"content\":\"more\",\"append\":true}"));
        assertEquals("original", read("ro.txt"), "预览必须是只读的");
    }

    @Test
    void 追加二进制文件被拒绝() throws Exception {
        Path file = tempDir.resolve("bin.dat");
        byte[] raw = new byte[32];
        raw[3] = 0;
        Files.write(file, raw);

        ToolResult result = tool.execute(ctx(), json("{\"path\":\"bin.dat\",\"content\":\"x\",\"append\":true}"));
        assertFalse(result.ok());
        assertEquals(32, Files.size(file), "二进制文件不得被追加坏");
    }

    @Test
    void 追加越界路径被拒绝() throws Exception {
        ToolResult result = tool.execute(ctx(), json("{\"path\":\"../out.txt\",\"content\":\"x\",\"append\":true}"));
        assertFalse(result.ok());
        assertTrue(result.content().contains("超出工作区"), result.content());
    }
}
