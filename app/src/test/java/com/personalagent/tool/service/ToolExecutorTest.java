package com.personalagent.tool.service;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.file.Path;
import java.time.Duration;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import tools.jackson.databind.json.JsonMapper;

import com.personalagent.tool.FakeTool;
import com.personalagent.tool.dto.ToolContext;
import com.personalagent.tool.exception.ToolFailureException;
import com.personalagent.tool.support.ToolErrors;

/** 21.1 T5, T6. */
class ToolExecutorTest {

    final ExecutorService pool = Executors.newVirtualThreadPerTaskExecutor();
    final ToolExecutor executor = new ToolExecutor(pool);
    final ToolContext ctx = new ToolContext("s1", Path.of("."));
    final JsonMapper json = JsonMapper.builder().build();

    @AfterEach
    void tearDown() {
        pool.shutdownNow();
    }

    @Test
    void T5_시간_초과면_TIMEOUT을_반환하고_실행_스레드를_인터럽트() throws Exception {
        FakeTool tool = new FakeTool("slow", false).timeout(Duration.ofMillis(100)).sleeping(Duration.ofSeconds(10));

        long start = System.nanoTime();
        String result = executor.executeSafely(tool, json.createObjectNode(), ctx);

        assertThat(Duration.ofNanos(System.nanoTime() - start)).isLessThan(Duration.ofSeconds(2));
        assertThat(result).isEqualTo(ToolErrors.of("TIMEOUT", "slow 실행 시간이 초과되었습니다"));
        assertThat(tool.awaitFinished(2000)).isTrue();
        assertThat(tool.wasInterrupted()).isTrue();
    }

    @Test
    void T6_ToolFailureException은_해당_코드() {
        FakeTool tool = new FakeTool("t", false).behavior(a -> {
            throw new ToolFailureException("FILE_NOT_FOUND", "없음");
        });
        assertThat(executor.executeSafely(tool, json.createObjectNode(), ctx))
                .isEqualTo("{\"error\":\"FILE_NOT_FOUND\",\"message\":\"없음\"}");
    }

    @Test
    void T6_일반_예외는_FAILED() {
        FakeTool tool = new FakeTool("t", false).behavior(a -> {
            throw new IllegalStateException("boom");
        });
        assertThat(executor.executeSafely(tool, json.createObjectNode(), ctx))
                .isEqualTo("{\"error\":\"FAILED\",\"message\":\"boom\"}");
    }

    @Test
    void 정상_결과_반환() {
        FakeTool tool = new FakeTool("t", false).behavior(a -> "done");
        assertThat(executor.executeSafely(tool, json.createObjectNode(), ctx)).isEqualTo("done");
    }
}
