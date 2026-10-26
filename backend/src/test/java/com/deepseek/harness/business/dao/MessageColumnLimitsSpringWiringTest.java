package com.deepseek.harness.business.dao;

import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.ApplicationContext;
import org.springframework.test.context.TestPropertySource;

/**
 * {@code MessageColumnLimits} 的 Spring 装配测试。
 *
 * <p>存在的理由：本类除 Spring 注入用的构造器外，还有一个测试用的 private 构造器。
 * Spring 在「存在多个构造器且都没有 {@code @Autowired}」时无法抉择，会退回寻找无参构造器，
 * 直接让应用启动失败：{@code No default constructor found}。
 *
 * <p>这类问题普通单元测试（直接 new 对象）永远发现不了 —— 只有真正拉起容器才会暴露，
 * 而且是在用户启动应用时才炸。因此这里必须用 {@link SpringBootTest} 加载真实上下文。
 *
 * <p>刻意排除数据源自动配置：本测试只验证「Bean 能被创建」，不依赖真实 MySQL。
 * 无数据源时 {@code ObjectProvider} 取不到 JdbcTemplate，正好也覆盖了「无数据源降级」路径。
 */
@SpringBootTest(classes = MessageColumnLimits.class)
@TestPropertySource(
        properties =
                "spring.autoconfigure.exclude=org.springframework.boot.autoconfigure.jdbc.DataSourceAutoConfiguration")
class MessageColumnLimitsSpringWiringTest {

    @Autowired
    private ApplicationContext context;

    @Test
    void 容器中存在messageColumnLimits且可用() {
        MessageColumnLimits limits = context.getBean(MessageColumnLimits.class);
        assertNotNull(limits, "MessageColumnLimits 必须能被 Spring 注入");

        // 无数据源时不应抛异常，按保守上限工作
        int limit = limits.limitBytes(MessageColumnLimits.TOOL_CALLS);
        assertTrue(limit > 0, "无数据源时也应给出可用的保守上限，实际：" + limit);
    }
}
