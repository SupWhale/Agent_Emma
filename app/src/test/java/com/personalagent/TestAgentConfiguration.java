package com.personalagent;

import java.time.Duration;
import java.util.List;

import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;

import com.personalagent.model.FakeModelStrategy;
import com.personalagent.model.service.ModelRouter;
import com.personalagent.tool.FakeTool;

/** 통합 테스트용 가짜 모델("local")과 가짜 도구(fake_tool, fake_danger). */
@TestConfiguration(proxyBeanMethods = false)
public class TestAgentConfiguration {

    @Bean
    FakeModelStrategy fakeModelStrategy() {
        return new FakeModelStrategy("local");
    }

    @Bean
    @Primary
    ModelRouter testModelRouter(FakeModelStrategy fake) {
        return new ModelRouter(List.of(fake), 0, Duration.ofMillis(1));
    }

    @Bean
    FakeTool fakeTool() {
        return new FakeTool("fake_tool", false);
    }

    @Bean
    FakeTool fakeDangerTool() {
        return new FakeTool("fake_danger", true);
    }

    /** MCP 자동 허용(agent.mcp.auto-approve-tools) 확인용 위험 도구. */
    @Bean
    FakeTool fakeAutoTool() {
        return new FakeTool("fake_auto", true);
    }
}
