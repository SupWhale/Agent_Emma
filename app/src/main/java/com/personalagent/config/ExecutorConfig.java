package com.personalagent.config;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/** 요청·도구·워커 실행용 가상 스레드 실행기. */
@Configuration(proxyBeanMethods = false)
public class ExecutorConfig {

    /** 요청 1건(chat.send) 처리와 요청 타임아웃 감시용. */
    @Bean(destroyMethod = "shutdownNow")
    public ExecutorService agentExecutor() {
        return Executors.newVirtualThreadPerTaskExecutor();
    }

    /** 도구 실행용. Future.cancel(true)로 실행 스레드를 인터럽트할 수 있어야 한다. */
    @Bean(destroyMethod = "shutdownNow")
    public ExecutorService toolExecutor() {
        return Executors.newVirtualThreadPerTaskExecutor();
    }

    /** Worker 루프 실행용. */
    @Bean(destroyMethod = "shutdownNow")
    public ExecutorService workerExecutor() {
        return Executors.newVirtualThreadPerTaskExecutor();
    }
}
