package com.deepseek.harness.config;

import com.baomidou.mybatisplus.annotation.DbType;
import com.baomidou.mybatisplus.extension.plugins.MybatisPlusInterceptor;
import com.baomidou.mybatisplus.extension.plugins.inner.PaginationInnerInterceptor;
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
 */
@Configuration
public class MybatisPlusConfig {

    @Bean
    public MybatisPlusInterceptor mybatisPlusInterceptor() {
        MybatisPlusInterceptor interceptor = new MybatisPlusInterceptor();
        // 指定 DbType 而不是让插件运行时猜：本项目只连 MySQL，
        // 显式声明可省掉每次分页时「探测数据库类型」的那次额外连接/元数据查询。
        interceptor.addInnerInterceptor(new PaginationInnerInterceptor(DbType.MYSQL));
        return interceptor;
    }
}
