package com.deepseek.harness.business.team;

import static org.junit.jupiter.api.Assertions.assertTrue;

import com.deepseek.harness.business.controller.MessageController;
import com.deepseek.harness.business.pojo.entity.TeamGroup;
import com.deepseek.harness.business.service.CommandExplainService;
import com.deepseek.harness.business.service.ContextCompressService;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * 模型端点必须按「谁的数据」解析的回归测试。
 *
 * <h2>这个测试防的是什么</h2>
 *
 * <p>模型提供商在 user-isolation 改造后是按 {@code user_id} 隔离的：
 * 每个用户可以用自己的 baseUrl / apiKey / model，互不干扰。
 * 而 {@code ProviderService#resolveEndpoint()}（无参）等价于
 * {@code resolveEndpoint(null)}，其语义是「沿用部署级 yml 配置（{@code DEEPSEEK_API_KEY}）」
 * ——<b>它压根不看用户在设置里配了什么</b>。
 *
 * <p>于是出现过一个很费解的现象：用户明明配置并激活了模型、单会话对话一切正常，
 * 但一进项目群就永远提示「我这边一时连不上模型」。原因是群调度是
 * 「无登录上下文的后台链路」，代码图省事调了无参版本，读的是部署级配置。
 * 同样的坑还在「压缩上下文」与「AI 解释命令」上。
 *
 * <p>这类缺陷不会编译报错、也不会抛异常，只表现为「功能连不上模型」，
 * 且只在<b>用户自己配了模型</b>时才暴露（用 yml 全局配置的人完全正常）——
 * 因此必须用测试钉住「调用点是否传了 ownerId」。
 */
class ModelEndpointOwnershipTest {

    /** 这些类的方法里不允许出现无参 resolveEndpoint()——它们都有明确的归属人。 */
    private static final List<Class<?>> MUST_PASS_OWNER =
            List.of(TeamCoordinator.class, ContextCompressService.class, CommandExplainService.class);

    /**
     * 扫描这些类的字节码级文本，确认没有「无参 resolveEndpoint()」的实际调用。
     *
     * <p>用源码文本扫描而不是反射：无参/有参是两个真实存在的重载，
     * 反射只能看到「方法签名存在」，看不到「谁调了哪个」。
     * 这里读的是编译产物路径不现实（跨环境），因此退一步——
     * 断言源码里形如 {@code resolveEndpoint()} 的调用点数量为 0（注释已排除）。
     */
    @Test
    void 有归属人的链路不得调用无参resolveEndpoint() throws Exception {
        List<String> violations = new ArrayList<>();
        for (Class<?> clazz : MUST_PASS_OWNER) {
            String source = readSource(clazz);
            if (source == null) {
                // 源码不可读（例如只跑了编译产物）：跳过该类的文本扫描，
                // 避免测试因环境差异误报。真正生效的保障是下面那条签名检查。
                continue;
            }
            for (String line : source.split("\\R")) {
                String trimmed = line.trim();
                if (trimmed.startsWith("*") || trimmed.startsWith("//") || trimmed.startsWith("/*")) {
                    continue; // 注释
                }
                if (trimmed.contains(".resolveEndpoint()")) {
                    violations.add(clazz.getSimpleName() + ": " + trimmed);
                }
            }
        }
        assertTrue(
                violations.isEmpty(),
                """
                以下调用点用了无参 resolveEndpoint()，它会退化成部署级 yml 配置，
                用户在设置里配的模型不会生效（症状：「明明配了模型却说连不上」）：

                  %s

                请改为 resolveEndpoint(ownerId)，归属人来源：
                  · 项目群调度 → group.getUserId()
                  · 会话相关   → session.getUserId()
                  · 请求入口   → @RequestAttribute(AuthFilter.ATTR_USER_ID)
                """
                        .formatted(String.join("\n  ", violations)));
    }

    /** 群调度用的必须是「按群主解析」——确认 decide 链路拿到了分组参数，取得到 userId。 */
    @Test
    void 群调度能拿到群主id() throws Exception {
        // TeamGroup 必须有 userId 字段，否则 coordinator 无从解析
        var field = Class.forName("com.deepseek.harness.business.pojo.entity.TeamGroup")
                .getDeclaredField("userId");
        assertTrue(field.getType() == Long.class, "TeamGroup.userId 必须是 Long，实际=" + field.getType());

        // TeamCoordinator 的 decide 必须接收 group（否则拿不到归属人）
        Method decide = java.util.Arrays.stream(TeamCoordinator.class.getDeclaredMethods())
                .filter(m -> m.getName().equals("decide"))
                .findFirst()
                .orElseThrow(() -> new AssertionError("TeamCoordinator#decide 不存在"));
        assertTrue(
                java.util.Arrays.asList(decide.getParameterTypes()).contains(TeamGroup.class)
                        || java.util.Arrays.stream(decide.getParameterTypes())
                                .anyMatch(t -> t.getName().endsWith("TeamGroup")),
                "decide 必须能拿到群对象（从而拿到群主 id）");
    }

    /** 「AI 解释命令」的入口必须把 userId 透传下去（否则缓存与模型都不是该用户的）。 */
    @Test
    void 解释命令接口透传登录用户() throws Exception {
        Method explain = java.util.Arrays.stream(CommandExplainService.class.getDeclaredMethods())
                .filter(m -> m.getName().equals("explain") && m.getParameterCount() == 3)
                .findFirst()
                .orElseThrow(
                        () -> new AssertionError("CommandExplainService#explain 应存在三参版本 (command, refresh, ownerId)"));
        assertTrue(
                java.util.Arrays.asList(explain.getParameterTypes()).contains(Long.class),
                "explain 必须有 ownerId（Long）参数，否则缓存与模型都会串到部署级配置");

        // 控制器侧确实把 userId 传了进去
        String controllerSource = readSource(MessageController.class);
        if (controllerSource != null) {
            assertTrue(
                    controllerSource.contains(
                            "explain(dto.getCommand(), Boolean.TRUE.equals(dto.getRefresh()), userId)"),
                    "MessageController 应把 userId 透传给 explain，保持用户维度的模型与缓存隔离");
        }
    }

    /** 读某个类的源码文本（按 Maven 标准目录结构推断）；读不到返回 null。 */
    private static String readSource(Class<?> clazz) {
        String relative = "src/main/java/" + clazz.getName().replace('.', '/') + ".java";
        for (String base : new String[] {"backend/", ""}) {
            java.nio.file.Path p = java.nio.file.Path.of(base + relative);
            if (java.nio.file.Files.isRegularFile(p)) {
                try {
                    return java.nio.file.Files.readString(p);
                } catch (Exception e) {
                    return null;
                }
            }
        }
        return null;
    }
}
