package org.imtp.server.config;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * 业务异步执行器（JDK 21 虚拟线程），避免 HTTP/Redis/DB 阻塞 Netty EventLoop IO 线程
 */
@Configuration
public class ServerExecutorConfig {

    @Bean(name = "imBusinessExecutor", destroyMethod = "close")
    public ExecutorService imBusinessExecutor() {
        return Executors.newVirtualThreadPerTaskExecutor();
    }
}
