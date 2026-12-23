package com.personalagent.redis.repository;

import java.util.List;

import org.springframework.core.io.ClassPathResource;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.stereotype.Repository;

import com.personalagent.config.AgentProperties;
import com.personalagent.redis.support.RedisKeys;

import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.ObjectMapper;

/** {@code agent:orchestrator:{orchestrator_id}} Hash 접근. workers_id는 Lua 스크립트로만 변경한다. */
@Repository
public class OrchestratorRepository {

    private static final RedisScript<Long> ADD_WORKER =
            RedisScript.of(new ClassPathResource("lua/add_worker.lua"), Long.class);
    private static final RedisScript<Long> REMOVE_WORKER =
            RedisScript.of(new ClassPathResource("lua/remove_worker.lua"), Long.class);

    private final StringRedisTemplate redis;
    private final ObjectMapper objectMapper;
    private final String key;
    private final String orchestratorId;

    public OrchestratorRepository(StringRedisTemplate redis, ObjectMapper objectMapper, AgentProperties props) {
        this.redis = redis;
        this.objectMapper = objectMapper;
        this.orchestratorId = props.orchestratorId();
        this.key = RedisKeys.orchestrator(orchestratorId);
    }

    /** 오케스트레이터 Hash가 없으면 초기값으로 만든다. */
    public void ensureExists() {
        redis.opsForHash().putIfAbsent(key, "orchestrator_id", orchestratorId);
        redis.opsForHash().putIfAbsent(key, "workers_id", "[]");
        redis.opsForHash().putIfAbsent(key, "used_time", "0");
    }

    /** 진행 중인 워커 호출 추가. */
    public void addCallId(String callId) {
        redis.execute(ADD_WORKER, List.of(key), callId);
    }

    /** 진행 중인 워커 호출 제거. */
    public void removeCallId(String callId) {
        redis.execute(REMOVE_WORKER, List.of(key), callId);
    }

    /** 진행 중인 워커 호출 목록. "{}"(빈 Lua 테이블)도 빈 목록으로 처리한다. */
    public List<String> getRunningCallIds() {
        Object raw = redis.opsForHash().get(key, "workers_id");
        if (raw == null) {
            return List.of();
        }
        String json = ((String) raw).trim();
        if (json.isEmpty() || json.equals("{}")) {
            return List.of();
        }
        return objectMapper.readValue(json, new TypeReference<List<String>>() {});
    }

    /** 누적 요청 처리 시간 증가. */
    public void addUsedTime(long ms) {
        redis.opsForHash().increment(key, "used_time", ms);
    }

    /** workers_id 원본 문자열 (테스트·점검용). */
    public String rawWorkersId() {
        return (String) redis.opsForHash().get(key, "workers_id");
    }
}
