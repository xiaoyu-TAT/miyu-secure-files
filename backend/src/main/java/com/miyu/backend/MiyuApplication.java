package com.miyu.backend;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;

/**
 * 密屿后端的启动入口。Spring Boot 从本包向下扫描应用组件，读取 application.yml，
 * 并通过自动配置启动内嵌 Tomcat 和 Actuator 健康端点。
 */
@SpringBootApplication
public class MiyuApplication {

    /**
     * 启动并初始化 Spring 应用上下文。配置或端口异常由框架报告，启动失败时进程退出。
     *
     * @param args 传给 Spring Boot 的启动参数，例如本机调试时使用的配置覆盖项
     */
    public static void main(String[] args) {
        SpringApplication.run(MiyuApplication.class, args);
    }
}
