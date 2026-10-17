package com.deepseek.harness.business.controller;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.deepseek.harness.business.config.HarnessProperties;
import com.deepseek.harness.business.service.FileService;
import com.deepseek.harness.business.service.WorkspaceExportService;
import com.deepseek.harness.common.GlobalExceptionHandler;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

/**
 * 导出接口（{@code GET /api/v1/files/export}）的 HTTP 层测试。
 *
 * <p>用 standalone MockMvc 直接打真实控制器与真实服务，验证「浏览器拿到的到底是什么」：
 * 状态码、Content-Type、下载文件名、以及响应体确实是能解压出源文件的 ZIP。
 * 同时固定错误路径的语义——越界与超限必须在**写出任何字节之前**返回结构化 400，
 * 否则浏览器会拿到一个半截的坏包（这比报错更糟，用户以为下载成功了）。
 */
class FileControllerExportTest {

    @TempDir
    Path base;

    private MockMvc mockMvc;

    @BeforeEach
    void setUp() {
        FileService fileService = new FileService(new HarnessProperties());
        WorkspaceExportService exportService = new WorkspaceExportService(fileService);
        mockMvc = MockMvcBuilders.standaloneSetup(new FileController(fileService, exportService, new ObjectMapper()))
                // 业务异常 → { code, message, data } 的转换由 GlobalExceptionHandler 承担，
                // standalone 环境需显式注册，才能验证「写包前失败返回的是结构化 400」
                .setControllerAdvice(new GlobalExceptionHandler())
                .build();
    }

    private Path workspace() throws Exception {
        Path root = base.resolve("demo-ws");
        Files.createDirectories(root.resolve("src"));
        Files.writeString(root.resolve("src/App.java"), "class App {}\n");
        Files.writeString(root.resolve("README.md"), "# hi\n");
        return root;
    }

    /** 解出压缩包内的条目名（目录条目以 / 结尾）。 */
    private List<String> entryNames(byte[] archive) throws Exception {
        List<String> names = new ArrayList<>();
        try (ZipInputStream in = new ZipInputStream(new ByteArrayInputStream(archive), StandardCharsets.UTF_8)) {
            ZipEntry entry;
            while ((entry = in.getNextEntry()) != null) {
                names.add(entry.getName());
            }
        }
        return names;
    }

    @Test
    void 导出返回可解压的zip并带下载文件名() throws Exception {
        Path root = workspace();
        MvcResult result = mockMvc.perform(get("/api/v1/files/export").param("root", root.toString()))
                .andExpect(status().isOk())
                .andExpect(content().contentType("application/zip"))
                .andExpect(header().string("Content-Disposition", org.hamcrest.Matchers.containsString("attachment")))
                .andExpect(header().string("Content-Disposition", org.hamcrest.Matchers.containsString("demo-ws.zip")))
                .andExpect(header().string("X-Export-Files", "2"))
                .andReturn();

        List<String> names = entryNames(result.getResponse().getContentAsByteArray());
        assertTrue(names.contains("demo-ws/README.md"), names.toString());
        assertTrue(names.contains("demo-ws/src/App.java"), names.toString());
    }

    @Test
    void 响应体是字节流而非json包装() throws Exception {
        Path root = workspace();
        MvcResult result = mockMvc.perform(get("/api/v1/files/export").param("root", root.toString()))
                .andReturn();
        // 导出走原始字节流：前端用 <a href> 直接下载，不能被 { code, message, data } 包装污染
        String head = new String(result.getResponse().getContentAsByteArray(), 0, 2, StandardCharsets.ISO_8859_1);
        assertEquals("PK", head, "ZIP 应以 PK 魔数开头");
    }

    @Test
    void 导出子目录时包内顶层为该子目录() throws Exception {
        Path root = workspace();
        MvcResult result = mockMvc.perform(get("/api/v1/files/export")
                        .param("root", root.toString())
                        .param("dir", "src"))
                .andExpect(status().isOk())
                .andReturn();
        List<String> names = entryNames(result.getResponse().getContentAsByteArray());
        assertTrue(names.contains("src/App.java"), names.toString());
        assertTrue(names.stream().noneMatch(n -> n.contains("README.md")), names.toString());
    }

    @Test
    void 越界目录在写包前返回结构化400() throws Exception {
        Path root = workspace();
        Path outside = base.resolve("outside");
        Files.createDirectories(outside);
        Files.writeString(outside.resolve("secret.txt"), "secret\n");

        // 越界必须被拒绝，且响应是 JSON 错误体（说明尚未开始写 ZIP 字节）
        mockMvc.perform(get("/api/v1/files/export")
                        .param("root", root.toString())
                        .param("dir", "../outside"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value(400));
    }

    @Test
    void 根目录不存在时返回400() throws Exception {
        mockMvc.perform(get("/api/v1/files/export")
                        .param("root", base.resolve("not-exists").toString()))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value(400));
    }

    @Test
    void 缺少root参数时不会产出zip() throws Exception {
        // 关键语义：参数错误时绝不能回半截 ZIP（浏览器会把坏包当成下载成功）。
        // 具体状态码由全局异常兜底决定（既有的 MissingServletRequestParameterException → 500，
        // 与 /files/list 等接口行为一致，本次不改变该全局行为），这里只锁定「没有 ZIP 字节」。
        MvcResult result = mockMvc.perform(get("/api/v1/files/export")).andReturn();
        assertTrue(result.getResponse().getStatus() >= 400, "参数缺失应报错");
        String contentType = String.valueOf(result.getResponse().getContentType());
        assertFalse(contentType.contains("zip"), "不应返回 ZIP 内容：" + contentType);
    }
}
