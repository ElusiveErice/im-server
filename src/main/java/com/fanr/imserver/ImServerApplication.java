package com.fanr.imserver;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;

/**
 * 应用入口。
 *
 * 之前没有数据源，这里临时写了 exclude = DataSourceAutoConfiguration.class 跳过数据库自动配置。
 * 现在 im_m0 已建好、application.yml 里的 datasource 已启用，所以把 exclude 去掉，
 * 让 Spring Boot 正常创建 DataSource（HikariCP 连接池）。
 */
@SpringBootApplication
public class ImServerApplication {

    public static void main(String[] args) {
        SpringApplication.run(ImServerApplication.class, args);
    }

}