package com.personalagent.tool.service;

import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.stereotype.Component;

import tools.jackson.databind.JsonNode;

import com.personalagent.tool.AgentTool;
import com.personalagent.tool.dto.ToolContext;
import com.personalagent.tool.exception.ToolFailureException;
import com.personalagent.tool.support.ToolErrors;

/**
 * 도구를 타임아웃과 함께 실행하고, 모든 실패를 ToolErrors JSON 문자열로 변환한다.
 * 빈 이름은 실행기 빈 {@code toolExecutor}와 겹치지 않도록 {@code agentToolExecutor}로 지정한다.
 */
@Component("agentToolExecutor")
public class ToolExecutor {

    private static final Logger log = LoggerFactory.getLogger(ToolExecutor.class);

    private final ExecutorService toolExecutor;

    public ToolExecutor(@Qualifier("toolExecutor") ExecutorService toolExecutor) {
        this.toolExecutor = toolExecutor;
    }

    /** 도구 실행. 예외를 던지지 않고 결과 또는 오류 JSON을 반환한다. */
    public String executeSafely(AgentTool tool, JsonNode args, ToolContext ctx) {
        Future<String> future = toolExecutor.submit(() -> tool.execute(args, ctx));
        try {
            return future.get(tool.timeout().toMillis(), TimeUnit.MILLISECONDS);
        } catch (TimeoutException e) {
            future.cancel(true);
            return ToolErrors.of("TIMEOUT", tool.name() + " 실행 시간이 초과되었습니다");
        } catch (ExecutionException e) {
            if (e.getCause() instanceof ToolFailureException tf) {
                return ToolErrors.of(tf.code(), tf.getMessage());
            }
            log.warn("tool failed: {}", tool.name(), e.getCause());
            return ToolErrors.of("FAILED", String.valueOf(e.getCause().getMessage()));
        } catch (InterruptedException e) {
            future.cancel(true);
            Thread.currentThread().interrupt();
            return ToolErrors.of("INTERRUPTED", "실행이 중단되었습니다");
        }
    }
}
