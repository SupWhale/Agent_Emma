package com.personalagent.redis.repository;

import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Repository;

import com.personalagent.redis.support.RedisKeys;

/**
 * {@code agent:mcp_task:{task_id}} Hash 접근. 작업 상태 전체를 매번 덮어쓰며, 값이 없는 필드는 빈 문자열로 둔다.
 * 실행 중에도 TTL을 두어 서버가 비정상 종료돼도 키가 남지 않게 한다.
 * 재시작 후 이어 실행할 요청 JSON·대기 목록과 idempotency_key도 여기서 다룬다 (loop-control-design.md 3장).
 */
@Repository
public class McpTaskRepository {

    private final StringRedisTemplate redis;

    public McpTaskRepository(StringRedisTemplate redis) {
        this.redis = redis;
    }

    /** 작업 상태 저장 후 TTL 설정. */
    public void save(String taskId, Map<String, String> fields, Duration ttl) {
        String key = RedisKeys.mcpTask(taskId);
        redis.opsForHash().putAll(key, fields);
        redis.expire(key, ttl);
    }

    /** 작업 상태 조회. 없으면 빈 맵. */
    public Map<String, String> find(String taskId) {
        Map<String, String> result = new LinkedHashMap<>();
        redis.opsForHash().entries(RedisKeys.mcpTask(taskId))
                .forEach((k, v) -> result.put((String) k, (String) v));
        return result;
    }

    /** 작업 삭제 (대기열이 가득 차 시작하지 못한 작업). */
    public void delete(String taskId) {
        redis.delete(List.of(RedisKeys.mcpTask(taskId), RedisKeys.mcpTaskSpec(taskId)));
    }

    /** 원래 요청 JSON 저장. */
    public void saveSpec(String taskId, String json, Duration ttl) {
        redis.opsForValue().set(RedisKeys.mcpTaskSpec(taskId), json, ttl);
    }

    public Optional<String> findSpec(String taskId) {
        return Optional.ofNullable(redis.opsForValue().get(RedisKeys.mcpTaskSpec(taskId)));
    }

    /** 대기 목록 끝에 넣는다. */
    public void pushQueued(String taskId) {
        redis.opsForList().rightPush(RedisKeys.MCP_QUEUE, taskId);
    }

    /** 대기 목록에서 뺀다 (시작했거나 대기 중 취소됨). */
    public void removeQueued(String taskId) {
        redis.opsForList().remove(RedisKeys.MCP_QUEUE, 0, taskId);
    }

    /** 대기 목록 (넣은 순서). */
    public List<String> queued() {
        List<String> ids = redis.opsForList().range(RedisKeys.MCP_QUEUE, 0, -1);
        return ids == null ? List.of() : ids;
    }

    /** 키에 이 작업을 연결한다. 이미 다른 작업이 연결돼 있으면 false. */
    public boolean claimKey(String key, String taskId, Duration ttl) {
        return Boolean.TRUE.equals(redis.opsForValue().setIfAbsent(RedisKeys.mcpTaskKey(key), taskId, ttl));
    }

    public Optional<String> findKey(String key) {
        return Optional.ofNullable(redis.opsForValue().get(RedisKeys.mcpTaskKey(key)));
    }

    /** 작업을 만들지 못했을 때 키를 푼다. */
    public void deleteKey(String key) {
        redis.delete(RedisKeys.mcpTaskKey(key));
    }
}
