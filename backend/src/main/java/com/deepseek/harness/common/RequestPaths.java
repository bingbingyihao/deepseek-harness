package com.deepseek.harness.common;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import org.springframework.web.util.UriUtils;

/**
 * 请求路径归一化：让「过滤器看到的路径」与「Tomcat 实际路由的路径」保持一致。
 *
 * <p><b>为什么必须有它</b>：这是一个真实发生过的事故。{@code AuthFilter} 曾用未解码的
 * {@code getRequestURI()} 判断「是不是 /api 请求」，而 Tomcat 在路由阶段会做三件事：
 *
 * <ol>
 *   <li>解码百分号转义：{@code /%61pi/v1/sessions} → {@code /api/v1/sessions}；
 *   <li>剥掉 matrix 参数：{@code /api;x/v1/sessions} → {@code /api/v1/sessions}；
 *   <li>归一化 {@code .} / {@code ..} 段。
 * </ol>
 *
 * <p>于是攻击者只要给 URL 加一点变形，过滤器就认为「这不是 API 请求」而整体放行，
 * 请求却照样落到 Controller 上——登录校验、角色校验、归属校验同时失效。
 * {@code LocalAccessFilter} 当年踩过同一个坑并修好了，但新增的 {@code AuthFilter}
 * 没有复用那份经验，于是同一个洞在业务层复发了。
 *
 * <p><b>结论：同一条规则只留一份实现</b>。所有需要「按路径判定」的地方
 * （两个 Filter、登录守卫拦截器）都必须走本类，不允许再各自写一份。
 *
 * <p><b>失败策略是 fail-closed</b>：解码失败、{@code ..} 溢出到根之上时，
 * 一律<b>原样返回</b>而非抛异常或猜测。调用方的判定逻辑都是「命中白名单才放行」，
 * 原样返回的路径必然不命中任何白名单项，于是自动落到「完整校验」分支。
 * 也就是说：**异常路径往更严格的一侧走，而不是往放行的一侧走。**
 */
public final class RequestPaths {

    private RequestPaths() {}

    /**
     * 归一化请求 URI。
     *
     * @param rawUri {@code HttpServletRequest#getRequestURI()} 的原始值（未解码）
     * @return 以 {@code /} 开头、段已归一化的路径；入参为空时返回空串
     */
    public static String normalize(String rawUri) {
        if (rawUri == null || rawUri.isEmpty()) {
            return "";
        }
        String decoded;
        try {
            decoded = UriUtils.decode(rawUri, StandardCharsets.UTF_8);
        } catch (Exception e) {
            // 非法转义（如 /api/v1/%zz）：解不出来就原样返回，从而不匹配任何白名单
            return rawUri;
        }
        return normalizeSegments(decoded.replace('\\', '/'));
    }

    /**
     * 归一化路径中的 {@code .} / {@code ..} 段，并剥掉 {@code ;matrix} 参数。
     *
     * <p>顺序不可换：**必须先剥 {@code ;} 再判 {@code .}/{@code ..}**。
     * 若先判段名，{@code /api/..;x/admin} 会被当成普通段 {@code ..;x} 而留在路径里。
     *
     * <p>含越界 {@code ..}（溢出到根之上）时返回原值：无法安全归一化，
     * 交给调用方按「不匹配任何白名单」→ 完整校验处理。
     */
    private static String normalizeSegments(String path) {
        boolean trailingSlash = path.endsWith("/");
        List<String> out = new ArrayList<>();
        for (String segment : path.split("/", -1)) {
            // matrix 参数：Tomcat 路由时会把 ;x 剥掉，这里必须一致
            int semi = segment.indexOf(';');
            if (semi >= 0) {
                segment = segment.substring(0, semi);
            }
            if (segment.isEmpty() || ".".equals(segment)) {
                continue;
            }
            if ("..".equals(segment)) {
                if (out.isEmpty()) {
                    // 溢出到根之上：无法安全归一化，原样返回 → 不匹配白名单 → 完整校验
                    return path;
                }
                out.remove(out.size() - 1);
                continue;
            }
            out.add(segment);
        }
        if (out.isEmpty()) {
            return "/";
        }
        return "/" + String.join("/", out) + (trailingSlash ? "/" : "");
    }
}
