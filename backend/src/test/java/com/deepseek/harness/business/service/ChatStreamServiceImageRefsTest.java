package com.deepseek.harness.business.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.deepseek.harness.business.mcp.McpManager;
import com.deepseek.harness.business.tool.ToolRegistry;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.lang.reflect.Method;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * 图片识别工具卡里「待识别图片引用」的解析测试。
 *
 * <h2>为什么单独测这一层</h2>
 *
 * <p>待识别的图片<b>常常不在本地</b>：附件在对象存储（靠 key 访问）、或者是一个公网链接。
 * 前端拿到一个 key 是没法直接放进 {@code <img src>} 的 —— 需要按当前用户的存储配置
 * 拼出可访问地址（publicBase 前缀 / bucket 直链 / 后端代理下载）。这一步只有后端知道配置，
 * 所以必须在下发引用时解析好。
 *
 * <p>这里钉住四件事：
 * <ol>
 *   <li>公网链接直接当 url 用（不打多余的一次解析）；</li>
 *   <li>附件 key 会经 {@code ObjectStorageService} 解析出 url；</li>
 *   <li>解析不出来时不抛异常、也不影响其余字段（少一个 url 不能坏掉整张卡）；</li>
 *   <li>data URL（内联图）只留 {@code inline} 标记，base64 不入库。</li>
 * </ol>
 */
class ChatStreamServiceImageRefsTest {

    private final ObjectMapper objectMapper = new ObjectMapper();

    private ChatStreamService service(ObjectStorageService storage) {
        ChatStreamService svc = new ChatStreamService(
                null, // AgentWorkspaceService
                null,
                null,
                null,
                null,
                null,
                null,
                null,
                null,
                mock(McpManager.class),
                new ToolRegistry(List.of()),
                null,
                null,
                objectMapper,
                null,
                null);
        // 通过反射塞入字段注入的协作者（构造签名被既有单测固定，不能加参数）
        try {
            java.lang.reflect.Field f = ChatStreamService.class.getDeclaredField("objectStorageService");
            f.setAccessible(true);
            f.set(svc, storage);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
        return svc;
    }

    @SuppressWarnings("unchecked")
    private List<Map<String, Object>> refs(ChatStreamService svc, String args, Long userId) throws Exception {
        Method m = ChatStreamService.class.getDeclaredMethod("imageRefsOf", String.class, String.class, Long.class);
        m.setAccessible(true);
        return (List<Map<String, Object>>) m.invoke(svc, "recognize_image", args, userId);
    }

    private String args(String... images) throws Exception {
        return objectMapper.writeValueAsString(Map.of("images", List.of(images)));
    }

    @Test
    @DisplayName("公网链接：直接当 url 用（不必再去解析）")
    void 公网链接直接可用() throws Exception {
        ChatStreamService svc = service(null);
        var out = refs(svc, args("https://cdn.example.com/a.png"), 7L);
        assertNotNull(out);
        assertEquals(1, out.size());
        Map<String, Object> first = out.get(0);
        assertEquals("url", first.get("kind"));
        assertEquals("https://cdn.example.com/a.png", first.get("url"));
        assertEquals("https://cdn.example.com/a.png", first.get("ref"));
    }

    @Test
    @DisplayName("附件 key：经对象存储解析出可访问地址（放在 url 字段）")
    void 附件解析出可访问地址() throws Exception {
        ObjectStorageService storage = mock(ObjectStorageService.class);
        when(storage.resolveReadableUrl(eq("attachments/202601/x.png"), any()))
                .thenReturn("https://oss.example.com/pub/x.png");
        ChatStreamService svc = service(storage);

        var out = refs(svc, args("attachments/202601/x.png"), 7L);

        assertNotNull(out);
        Map<String, Object> first = out.get(0);
        assertEquals("attachment", first.get("kind"));
        assertEquals("attachments/202601/x.png", first.get("ref"), "原始 key 仍要保留（排查用）");
        assertEquals("https://oss.example.com/pub/x.png", first.get("url"), "解析出的可访问地址要下发给前端");
    }

    @Test
    @DisplayName("附件 key 带代理前缀时先归一化，再去解析")
    void 代理地址先归一成纯key() throws Exception {
        ObjectStorageService storage = mock(ObjectStorageService.class);
        when(storage.resolveReadableUrl(eq("attachments/202601/x.png"), any()))
                .thenReturn("/api/v1/attachments/attachments/202601/x.png");
        ChatStreamService svc = service(storage);

        var out = refs(svc, args("/api/v1/attachments/attachments/202601/x.png?t=123"), 7L);

        assertNotNull(out);
        assertEquals("attachment", out.get(0).get("kind"));
        // ref 保留用户原始输入（排查用）；url 才是归一化后解析出的可访问地址。
        // 桩上按「归一化后的纯 key」打桩，所以 url 有值即证明前缀与查询串被正确裁掉了。
        assertEquals(
                "/api/v1/attachments/attachments/202601/x.png?t=123", out.get(0).get("ref"));
        assertEquals("/api/v1/attachments/attachments/202601/x.png", out.get(0).get("url"), "归一化后应能解析出地址");
    }

    @Test
    @DisplayName("解析失败不影响其余字段：url 缺失但引用仍在（前端可回退）")
    void 解析失败不抛异常() throws Exception {
        ObjectStorageService storage = mock(ObjectStorageService.class);
        when(storage.resolveReadableUrl(any(), any())).thenThrow(new RuntimeException("存储未配置"));
        ChatStreamService svc = service(storage);

        var out = refs(svc, args("attachments/202601/x.png"), 7L);

        assertNotNull(out, "解析失败不该让整份引用消失");
        Map<String, Object> first = out.get(0);
        assertEquals("attachment", first.get("kind"));
        assertEquals("attachments/202601/x.png", first.get("ref"));
        assertNull(first.get("url"), "解析不出来就不带 url，前端回退到按 key 走代理下载");
    }

    @Test
    @DisplayName("内联图只留标记，base64 不入库")
    void 内联图不入库base64() throws Exception {
        ChatStreamService svc = service(null);
        var out = refs(svc, args("data:image/png;base64,iVBORw0KGgoAAAANSUhEUg=="), 7L);

        assertNotNull(out);
        Map<String, Object> first = out.get(0);
        assertEquals("data", first.get("kind"));
        assertEquals(true, first.get("inline"));
        assertNull(first.get("ref"), "base64 不能被写进记录");
        assertNull(first.get("url"));
        assertTrue(String.valueOf(first.get("name")).contains("内联"), "应给出可读的名字: " + first.get("name"));
    }

    @Test
    @DisplayName("一张卡里有多张图（URL + 附件混排）时各自解析，顺序保持不变")
    void 多张图各自解析() throws Exception {
        ObjectStorageService storage = mock(ObjectStorageService.class);
        when(storage.resolveReadableUrl(eq("attachments/202601/x.png"), any()))
                .thenReturn("https://oss.example.com/x.png");
        ChatStreamService svc = service(storage);

        var out = refs(svc, args("https://cdn.example.com/a.png", "attachments/202601/x.png"), 7L);

        assertNotNull(out);
        assertEquals(2, out.size());
        assertEquals("url", out.get(0).get("kind"));
        assertEquals("attachment", out.get(1).get("kind"));
        assertEquals("https://oss.example.com/x.png", out.get(1).get("url"));
    }
}
