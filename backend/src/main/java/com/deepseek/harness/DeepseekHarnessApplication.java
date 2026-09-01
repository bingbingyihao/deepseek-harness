package com.deepseek.harness;

import org.mybatis.spring.annotation.MapperScan;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;

/** DeepSeek Harness 后端服务入口。 */
@SpringBootApplication
@MapperScan("com.deepseek.harness.business.dao")
public class DeepseekHarnessApplication {

    public static void main(String[] args) {
        SpringApplication.run(DeepseekHarnessApplication.class, args);
    }
}
