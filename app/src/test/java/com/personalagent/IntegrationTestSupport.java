package com.personalagent;

import java.util.List;

import org.junit.jupiter.api.BeforeEach;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.test.context.ActiveProfiles;

import com.personalagent.model.FakeModelStrategy;
import com.personalagent.tool.FakeTool;

/**
 * Testcontainers(MySQL, Redis) 기반 통합 테스트 공통 설정.
 * WebSocket 컨테이너가 필요하므로 실제 포트로 기동한다. 테스트마다 Redis와 가짜 모델·도구를 초기화한다.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Import({TestcontainersConfiguration.class, TestAgentConfiguration.class})
@ActiveProfiles("test")
public abstract class IntegrationTestSupport {

    @Autowired
    protected StringRedisTemplate redis;
    @Autowired
    protected FakeModelStrategy fakeModel;
    @Autowired
    protected List<FakeTool> fakeTools;

    @BeforeEach
    void resetState() {
        redis.execute(connection -> {
            connection.serverCommands().flushDb();
            return null;
        }, true);
        fakeModel.reset();
        fakeTools.forEach(FakeTool::reset);
    }

    protected FakeTool fakeTool(String name) {
        return fakeTools.stream().filter(t -> t.name().equals(name)).findFirst().orElseThrow();
    }
}
