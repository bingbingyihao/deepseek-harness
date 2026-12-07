package com.deepseek.harness.business.service;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import org.junit.jupiter.api.Test;

/**
 * 工具轮次上限的回归测试。
 *
 * <p>背景：轮次上限是「模型陷在工具循环里出不来」的兜底阀门。此前它是个写死的 static 常量，
 * 且耗尽时的分支只在「一次工具都没执行过」时才把正文置空——结果就是跑满上限后本轮以 done 收尾、
 * 却既没有正文也没有任何提示，用户看到的就是「莫名中断」。现在的语义必须是：
 *
 * <ol>
 *   <li>上限可通过配置调整（默认 5000），而不是散落在代码里的魔法值；
 *   <li>配置成 0 / 负数属于误配，必须回退到默认值，绝不能变成「一轮都不跑」直接空响应。
 * </ol>
 *
 * <p>这里直接驱动真实的 {@code effectiveMaxToolRounds()}，避免只测常量导致语义漂移。
 */
class ChatStreamServiceMaxRoundsTest {

    /** 反射取私有字段/方法：这类兜底逻辑不值得为可测性放宽可见性。 */
    private ChatStreamService serviceWithMaxRounds(int value) throws Exception {
        ChatStreamService service = new ChatStreamService(
                null, // AgentWorkspaceService：本组用例不涉及知识库注入
                null, null, null, null, null, null, null, null, null, null, null, null, null, null, null);
        Field field = ChatStreamService.class.getDeclaredField("maxToolRounds");
        field.setAccessible(true);
        field.setInt(service, value);
        return service;
    }

    private int effective(ChatStreamService service) throws Exception {
        Method method = ChatStreamService.class.getDeclaredMethod("effectiveMaxToolRounds");
        method.setAccessible(true);
        return (int) method.invoke(service);
    }

    /** 默认值必须是大到正常任务碰不到、又能兜住死循环的量级。 */
    @Test
    void 默认轮次上限为5000() throws Exception {
        ChatStreamService service = new ChatStreamService(
                null, // AgentWorkspaceService：本组用例不涉及知识库注入
                null, null, null, null, null, null, null, null, null, null, null, null, null, null, null);
        assertEquals(5000, effective(service), "默认上限应为 5000，改小会误伤长任务、改大则死循环难以收敛");
    }

    /** 配置生效：运维把上限收紧后必须真的按新值执行。 */
    @Test
    void 配置值生效() throws Exception {
        assertEquals(200, effective(serviceWithMaxRounds(200)));
        assertEquals(1, effective(serviceWithMaxRounds(1)));
    }

    /** 误配成 0 时不能「一轮都不跑」：否则模型压根不会被调用，直接空响应。 */
    @Test
    void 配置为0时回退默认值() throws Exception {
        assertEquals(5000, effective(serviceWithMaxRounds(0)));
    }

    /** 误配成负数同理回退默认值，而不是让 while 循环一次都不进。 */
    @Test
    void 配置为负数时回退默认值() throws Exception {
        assertEquals(5000, effective(serviceWithMaxRounds(-1)));
    }

    /** 上限只与自身字段有关：不注入任何协作者也能读出来（保证单测可直接 new 实例驱动）。 */
    @Test
    void 不依赖Spring注入即可读取上限() throws Exception {
        ChatStreamService service = new ChatStreamService(
                null, // AgentWorkspaceService：本组用例不涉及知识库注入
                null, null, null, null, null, null, null, null, null, null, null, null, null, null, null);
        assertEquals(5000, effective(service));
    }
}
