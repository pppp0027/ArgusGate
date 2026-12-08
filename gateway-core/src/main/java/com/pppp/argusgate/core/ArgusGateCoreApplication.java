package com.pppp.argusgate.core;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;

@SpringBootApplication
public class ArgusGateCoreApplication {

    static final String NACOS_DEFAULT_LOGGING_PROPERTY = "nacos.logging.default.config.enabled";

    public static void main(String[] args) {
        disableNacosDefaultFileLogging();
        SpringApplication.run(ArgusGateCoreApplication.class, args);
    }

    /**
     * Nacos 客户端默认会加载自带的 logback 配置，把日志写到 ${user.home}/logs/nacos/。
     * 容器运行用户没有可写的 home 目录，logback reset 时会报 FileNotFoundException。
     * 项目日志统一输出到标准输出，因此禁用 Nacos 默认文件日志，让 Nacos 日志走应用日志配置。
     */
    static void disableNacosDefaultFileLogging() {
        System.setProperty(NACOS_DEFAULT_LOGGING_PROPERTY, "false");
    }
}
