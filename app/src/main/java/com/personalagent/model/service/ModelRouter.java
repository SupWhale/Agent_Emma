package com.personalagent.model.service;

import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Semaphore;
import java.util.function.Function;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import com.personalagent.common.exception.AgentException;
import com.personalagent.common.exception.ErrorCode;
import com.personalagent.config.AgentProperties;
import com.personalagent.model.ModelCallListener;
import com.personalagent.model.ModelStrategy;
import com.personalagent.model.dto.AgentMessage;
import com.personalagent.model.dto.ModelProgress;
import com.personalagent.model.dto.ModelReply;
import com.personalagent.model.dto.ToolDefinition;
import com.personalagent.model.exception.ModelTimeoutException;
import com.personalagent.model.exception.ModelUnavailableException;
import com.personalagent.model.openai.OpenAiStreamingModelStrategy;
import com.personalagent.model.springai.SpringAiOpenAiModelStrategy;

/**
 * 이름으로 모델 전략을 선택하고, 모델 서버 장애 시 재시도한다.
 * 동시에 보내는 모델 호출 수를 제한해(model-call.max-concurrent), 다른 호출을 기다리는 시간이
 * 모델 서버 쪽 대기열에서 시간 제한에 걸리지 않게 한다.
 */
@Component
public class ModelRouter {

    private static final Logger log = LoggerFactory.getLogger(ModelRouter.class);

    private final Map<String, ModelStrategy> strategies;
    private final int maxRetries;
    private final Duration backoff;
    private final Semaphore permits;

    /**
     * {@code agent.models} 설정 항목마다 전략을 생성한다.
     * stream이면 {@link OpenAiStreamingModelStrategy}, 아니면 {@link SpringAiOpenAiModelStrategy}.
     */
    @Autowired
    public ModelRouter(AgentProperties props) {
        this(props.models().stream()
                        .<ModelStrategy>map(m -> m.stream()
                                ? new OpenAiStreamingModelStrategy(m, props.modelCall())
                                : new SpringAiOpenAiModelStrategy(m, props.modelCall().readTimeout()))
                        .toList(),
                props.modelCall().maxRetries(), props.modelCall().backoff(), props.modelCall().maxConcurrent());
    }

    /** 전략 목록을 직접 지정한다 (테스트용). 동시 호출 수는 제한하지 않는다. */
    public ModelRouter(List<ModelStrategy> strategies, int maxRetries, Duration backoff) {
        this(strategies, maxRetries, backoff, Integer.MAX_VALUE);
    }

    /** 전략 목록과 동시 호출 수를 직접 지정한다 (테스트용). */
    public ModelRouter(List<ModelStrategy> strategies, int maxRetries, Duration backoff, int maxConcurrent) {
        Map<String, ModelStrategy> map = new LinkedHashMap<>();
        strategies.forEach(s -> map.put(s.name(), s));
        this.strategies = Map.copyOf(map);
        this.maxRetries = maxRetries;
        this.backoff = backoff;
        this.permits = new Semaphore(maxConcurrent, true);
    }

    /** 등록된 모델 이름인지 확인. */
    public boolean exists(String modelName) {
        return strategies.containsKey(modelName);
    }

    /** 진행 알림 없이 호출. */
    public ModelReply call(String modelName, String systemPrompt,
                           List<AgentMessage> history, List<ToolDefinition> tools) {
        return call(modelName, systemPrompt, history, tools, ModelCallListener.NONE);
    }

    /**
     * 모델 호출. 등록되지 않은 모델이면 MODEL_NOT_FOUND.
     * 시도마다 호출 허가를 받으며, 기다려야 하면 WAITING을 알린다. 백오프 동안에는 허가를 반납한 상태다.
     * {@link ModelUnavailableException}은 {@code backoff × 시도 횟수} 간격으로 재시도하고, 끝내 실패하면 그대로 던진다.
     * {@link ModelTimeoutException}은 재시도해도 같은 결과이므로 바로 던진다.
     */
    public ModelReply call(String modelName, String systemPrompt, List<AgentMessage> history,
                           List<ToolDefinition> tools, ModelCallListener listener) {
        return withRetry(modelName, listener, s -> s.call(systemPrompt, history, tools, listener));
    }

    /** 생각 없이 도구와 함께 호출 (MCP run_task의 thinking: false). 재시도·동시 호출 제한은 {@link #call}과 같다. */
    public ModelReply callWithoutThinking(String modelName, String systemPrompt, List<AgentMessage> history,
                                          List<ToolDefinition> tools, ModelCallListener listener) {
        return withRetry(modelName, listener, s -> s.callWithoutThinking(systemPrompt, history, tools, listener));
    }

    private ModelReply withRetry(String modelName, ModelCallListener listener, Function<ModelStrategy, ModelReply> call) {
        ModelStrategy strategy = strategies.get(modelName);
        if (strategy == null) {
            throw new AgentException(ErrorCode.MODEL_NOT_FOUND, "등록되지 않은 모델입니다: " + modelName);
        }
        for (int attempt = 0; ; attempt++) {
            acquire(listener);
            try {
                return call.apply(strategy);
            } catch (ModelUnavailableException e) {
                if (e instanceof ModelTimeoutException || attempt >= maxRetries) {
                    throw e;
                }
                log.warn("model unavailable (attempt {}/{}): {}", attempt + 1, maxRetries + 1, e.getMessage());
            } finally {
                permits.release();
            }
            sleep(backoff.multipliedBy(attempt + 1L));
        }
    }

    private void acquire(ModelCallListener listener) {
        if (permits.tryAcquire()) {
            return;
        }
        try {
            listener.onProgress(ModelProgress.of(ModelProgress.Phase.WAITING));
        } catch (RuntimeException e) {
            log.debug("progress listener failed: {}", e.toString());
        }
        long start = System.nanoTime();
        try {
            permits.acquire();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new AgentException(ErrorCode.REQUEST_TIMEOUT, "모델 호출 대기 중 중단되었습니다", e);
        }
        log.info("waited for model: {} ms", (System.nanoTime() - start) / 1_000_000);
    }

    private static void sleep(Duration d) {
        try {
            Thread.sleep(d);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new AgentException(ErrorCode.REQUEST_TIMEOUT, "모델 재시도 대기 중 중단되었습니다", e);
        }
    }
}
