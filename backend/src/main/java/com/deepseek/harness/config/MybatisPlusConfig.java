package com.deepseek.harness.config;

import com.baomidou.mybatisplus.annotation.DbType;
import com.baomidou.mybatisplus.extension.plugins.MybatisPlusInterceptor;
import com.baomidou.mybatisplus.extension.plugins.inner.PaginationInnerInterceptor;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * MyBatis-Plus 插件配置。
 *
 * <p><b>为什么必须有这个类</b>：MyBatis-Plus 的分页<b>不是</b>开箱即用的——
 * 没有 {@link PaginationInnerInterceptor} 时，{@code selectPage} 不会报错，
 * 它会<b>静默退化成全表查询</b>并返回 {@code total = 0}。这比报错更危险：
 * 接口看起来是成功的，前端分页却永远是「第 1 页 / 共 0 页」，而且每次都把全表捞进内存。
 *
 * <p>本项目此前没有任何分页查询（列表都是一次取全），所以缺这个 Bean 一直没暴露；
 * 后台管理的用户列表与 token 消耗明细是按页查的，必须补上。
 *
 * <h2>为什么要按开关选方言</h2>
 *
 * <p>分页插件是<b>生成 SQL</b> 的组件：{@code DbType.MYSQL} 下它会拼 {@code LIMIT ?, ?}，
 * 而 H2 兜底模式（{@code harness.db.type=h2}）需要它拼自己的分页语法。
 * 写死 {@code DbType.MYSQL} 时 H2 下不是「分页慢一点」，而是直接语法错误或结果错乱，
 * 因此方言必须跟着数据源走，不能固定在代码里。
 *
 * <p>取值来源与环境变量 {@code HARNESS_DB_TYPE} 同源（该变量同时决定激活哪个
 * {@code application-*.yml}），保证「数据源」和「分页方言」不会各说各话。
 */
@Configuration
public class MybatisPlusConfig {

    /**
     * 当前生效的数据库类型（{@code mysql} / {@code h2}）。
     *
     * <p>用 {@code @Value} 而不是注入某个 Properties 类：这个值只在建 Bean 的这一刻用一次，
     * 没有别处要读，多立一个配置类只是把「一个开关」拆成三处。
     */
    private final String dbType;

    public MybatisPlusConfig(@Value("${harness.db.type:mysql}") String dbType) {
        this.dbType = dbType;
    }

    @Bean
    public MybatisPlusInterceptor mybatisPlusInterceptor() {
        MybatisPlusInterceptor interceptor = new MybatisPlusInterceptor();
        // 显式指定 DbType 而不是让插件运行时猜：省掉每次分页时「探测数据库类型」的
        // 那次额外连接/元数据查询，也让行为在启动时就确定下来。
        interceptor.addInnerInterceptor(new PaginationInnerInterceptor(dialect()));
        return interceptor;
    }

    /**
     * 开关值 → MyBatis-Plus 方言。
     *
     * <p>非法/空值一律回落 MySQL：这是历史行为，也是绝大多数部署的真实情况；
     * 宁可让「写错开关的人」继续跑在原来的库上，也不要因为一个拼写错误就换一套方言。
     * 真正生效的类型会由 {@code DbStartupReport} 在启动日志里打出来。
     */
    private DbType dialect() {
        return "h2".equalsIgnoreCase(dbType == null ? null : dbType.trim()) ? DbType.H2 : DbType.MYSQL;
    }
}
