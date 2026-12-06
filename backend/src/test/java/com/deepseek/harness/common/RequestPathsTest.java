package com.deepseek.harness.common;

import static org.junit.jupiter.api.Assertions.assertEquals;

import org.junit.jupiter.api.Test;

/**
 * 路径归一化器测试。
 *
 * <p>这个类是整个鉴权链条的地基：两个 Filter 与业务层拦截器都用它决定「这条请求是不是 /api」。
 * 它一旦与 Tomcat 的实际路由行为不一致，上层所有白名单判定都会失准——
 * 这正是 {@code AuthFilter} 上次出事的方式（当时它压根没做归一化）。
 */
class RequestPathsTest {

    @Test
    void 明文路径原样保留() {
        assertEquals("/api/v1/sessions", RequestPaths.normalize("/api/v1/sessions"));
    }

    @Test
    void 解码百分号转义() {
        assertEquals("/api/v1/sessions", RequestPaths.normalize("/%61pi/v1/sessions"));
        assertEquals("/api/v1/sessions", RequestPaths.normalize("/a%70i/v1/sessions"));
        assertEquals("/api/v1/sessions", RequestPaths.normalize("/ap%69/v1/sessions"));
        assertEquals("/api/v1/sessions", RequestPaths.normalize("/%61%70%69/v1/sessions"));
        // 段内编码
        assertEquals("/api/v1/config", RequestPaths.normalize("/api/v1/%63onfig"));
    }

    @Test
    void 剥掉matrix参数() {
        // Tomcat 路由时会把 ;x 剥掉，归一化必须一致，否则 /api;x/... 被判成「非 /api」而放行
        assertEquals("/api/v1/sessions", RequestPaths.normalize("/api;x/v1/sessions"));
        assertEquals("/api/v1/sessions", RequestPaths.normalize("/api;/v1/sessions"));
        assertEquals("/api/v1/sessions", RequestPaths.normalize("/api/v1/sessions;jsessionid=abc"));
    }

    @Test
    void 归一化点段() {
        assertEquals("/api/v1/sessions", RequestPaths.normalize("/foo/../api/v1/sessions"));
        assertEquals("/api/v1/sessions", RequestPaths.normalize("/api/./v1/./sessions"));
        assertEquals("/api/v1/sessions", RequestPaths.normalize("/api/v1/x/../sessions"));
    }

    @Test
    void 多重斜杠折叠() {
        assertEquals("/api/v1/sessions", RequestPaths.normalize("//api///v1/sessions"));
    }

    @Test
    void 反斜杠按分隔符处理() {
        assertEquals("/api/v1/sessions", RequestPaths.normalize("/api\\v1\\sessions"));
    }

    @Test
    void 越界上跳不归一化_原样返回从而不匹配白名单() {
        // 溢出到根之上无法安全归一化：原样返回 → 不匹配任何白名单 → 走完整校验（fail-closed）
        String raw = "/../api/v1/sessions";
        assertEquals(raw, RequestPaths.normalize(raw));
    }

    @Test
    void 非法转义原样返回() {
        String raw = "/api/v1/%zz";
        assertEquals(raw, RequestPaths.normalize(raw));
    }

    @Test
    void 空值安全() {
        assertEquals("", RequestPaths.normalize(null));
        assertEquals("", RequestPaths.normalize(""));
        assertEquals("/", RequestPaths.normalize("/"));
    }

    @Test
    void 编码的点段同样被归一化() {
        // %2e%2e 解码后就是 ..，必须按上跳处理
        assertEquals("/api/v1/sessions", RequestPaths.normalize("/api/v1/x/%2e%2e/sessions"));
    }
}
