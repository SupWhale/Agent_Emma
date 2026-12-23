package com.personalagent.mcp.config;

import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.SynchronousQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.web.servlet.FilterRegistrationBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.Ordered;

import com.personalagent.config.AgentProperties;
import com.personalagent.mcp.security.McpAuthFilter;

/** MCP 서버 인증 필터와 작업 실행기. */
@Configuration(proxyBeanMethods = false)
public class McpConfig {

    private static final Logger log = LoggerFactory.getLogger(McpConfig.class);

    /** /mcp에만 적용하는 인증 필터. */
    @Bean
    public FilterRegistrationBean<McpAuthFilter> mcpAuthFilter(AgentProperties props) {
        if (!props.mcp().enabled()) {
            log.info("MCP 비활성: MCP_ACCESS_TOKEN이 설정되지 않아 /mcp 요청을 모두 거부합니다");
        }
        FilterRegistrationBean<McpAuthFilter> bean = new FilterRegistrationBean<>(new McpAuthFilter(props.mcp()));
        bean.addUrlPatterns("/mcp");
        bean.setOrder(Ordered.HIGHEST_PRECEDENCE + 10);
        return bean;
    }

    /** MCP 작업 실행기: 동시 max-concurrent-tasks개, 대기열 max-queued-tasks개. 넘치면 RejectedExecutionException(BUSY). */
    @Bean(destroyMethod = "shutdownNow")
    public ThreadPoolExecutor mcpTaskExecutor(AgentProperties props) {
        int threads = props.mcp().maxConcurrentTasks();
        int queued = props.mcp().maxQueuedTasks();
        BlockingQueue<Runnable> queue = queued == 0 ? new SynchronousQueue<>() : new LinkedBlockingQueue<>(queued);
        return new ThreadPoolExecutor(threads, threads, 0L, TimeUnit.MILLISECONDS, queue,
                Thread.ofVirtual().name("mcp-task-", 0).factory(), new ThreadPoolExecutor.AbortPolicy());
    }
}
