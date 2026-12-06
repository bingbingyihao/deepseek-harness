package com.deepseek.harness.business.team;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import org.junit.jupiter.api.Test;

/**
 * 项目群「用哪个模型」的回归测试。
 *
 * <h2>这里曾经同时存在两个缺陷</h2>
 *
 * <p><b>缺陷一：群链路整体读不到用户配置</b>。
 * {@code ChatStreamService#runHeadless} 建了 {@code Run} 却从不设置 {@code run.userId}，
 * 于是 {@code resolveEndpoint(null)} 回退到部署级 yml 配置——用户在「设置-模型」里
 * 选中的模型对项目群完全不生效，单会话正常、群里永远是默认的 DeepSeek。
 *
 * <p><b>缺陷二：成员级模型选择从未生效</b>。
 * 群成员面板可以「按活儿的轻重给不同成员配不同模型」，选择确实写进了
 * {@code team_member.model}，也回显在界面上，但执行时从未读取它——
 * 配置看起来生效了，实际全群跑同一个模型。
 *
 * <h2>为什么用反射而不是跑一次真实调用</h2>
 *
 * <p>真跑要连模型 API，CI 里不可能稳定。这两条缺陷的本质都很「结构性」：
 * 「字段有没有被赋值」「参数有没有被传下去」。反射能精确定位，
 * 且一旦有人又把参数删掉，测试立刻失败。
 */
class TeamMemberModelOverrideTest {

    /** Run 必须带 modelOverride 字段（成员级模型生效的载体）。 */
    @Test
    void Run必须有modelOverride字段() throws Exception {
        Class<?> runClass = Class.forName("com.deepseek.harness.business.service.ChatStreamService$Run");
        Field field = runClass.getDeclaredField("modelOverride");
        assertEquals(String.class, field.getType(), "modelOverride 必须是 String");
    }

    /** runHeadless 必须提供带 modelOverride 的重载（5 参）。 */
    @Test
    void runHeadless提供模型覆盖重载() throws Exception {
        Class<?> clazz = Class.forName("com.deepseek.harness.business.service.ChatStreamService");
        Method withOverride = java.util.Arrays.stream(clazz.getDeclaredMethods())
                .filter(m -> m.getName().equals("runHeadless"))
                .filter(m -> m.getParameterCount() == 5)
                .findFirst()
                .orElseThrow(() -> new AssertionError(
                        "runHeadless 缺少 5 参重载 (sessionId, content, listener, timeoutMs, modelOverride)，"
                                + "群成员的模型选择将无法生效"));

        Class<?>[] types = withOverride.getParameterTypes();
        assertEquals(String.class, types[types.length - 1], "最后一个参数必须是 modelOverride(String)");
        assertTrue(Modifier.isPublic(withOverride.getModifiers()), "必须是 public 才能被 TeamAgentRunner 调用");
    }

    /** 旧的 4 参重载必须保留（既有调用方不受影响）。 */
    @Test
    void 保留原有四参重载() throws Exception {
        Class<?> clazz = Class.forName("com.deepseek.harness.business.service.ChatStreamService");
        boolean exists = java.util.Arrays.stream(clazz.getDeclaredMethods())
                .anyMatch(m -> m.getName().equals("runHeadless") && m.getParameterCount() == 4);
        assertTrue(exists, "4 参 runHeadless 应保留，避免破坏既有调用点");
    }

    /** TeamMember 必须有 model 字段（面板按成员选模型的数据载体）。 */
    @Test
    void TeamMember有model字段() throws Exception {
        Field field = Class.forName("com.deepseek.harness.business.pojo.entity.TeamMember")
                .getDeclaredField("model");
        assertEquals(String.class, field.getType());
    }

    /**
     * 执行侧必须把 member.getModel() 传下去。
     *
     * <p>用源码文本断言：反射只能看到「方法存在」，看不到「调用点传了什么」。
     * 而这条缺陷恰恰是「参数存在但没人传」——必须盯住调用点。
     */
    @Test
    void 执行时把成员模型传给runHeadless() throws Exception {
        String src = readSource(TeamAgentRunner.class);
        assertNotNull(src, "应能读到 TeamAgentRunner 源码");
        assertTrue(
                src.contains("member.getModel()"),
                "TeamAgentRunner 必须把 member.getModel() 传给 runHeadless，" + "否则成员级模型选择只是界面上的装饰");
    }

    /** 模型解析必须按归属人，且不再出现「无参 resolveEndpoint()」。 */
    @Test
    void 群调度按群主解析模型() throws Exception {
        String coordinator = readSource(TeamCoordinator.class);
        assertNotNull(coordinator);
        assertTrue(coordinator.contains("resolveEndpoint(ownerOf(group))"), "TeamCoordinator 必须按群（群主）解析端点");

        String stream = readSource(Class.forName("com.deepseek.harness.business.service.ChatStreamService"));
        assertNotNull(stream, "应能读到 ChatStreamService 源码");
        assertTrue(stream.contains("run.userId = headlessSession"), "runHeadless 必须把会话归属人挂到 Run 上，否则群链路会回落到部署级 yml 配置");
    }

    /** 读源码（按 Maven 标准目录推断）；读不到返回 null 由调用方断言。 */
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
