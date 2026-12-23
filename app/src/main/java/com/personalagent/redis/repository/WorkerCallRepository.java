package com.personalagent.redis.repository;

import java.util.LinkedHashMap;
import java.util.Map;

import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Repository;

import com.personalagent.common.support.TimeProvider;
import com.personalagent.config.AgentProperties;
import com.personalagent.redis.support.RedisKeys;

/** {@code agent:worker_call:{call_id}} Hash 접근. */
@Repository
public class WorkerCallRepository {

    /** 현재 사용하는 호출 유형 (동기 위임). */
    public static final String ORDER_TYPE_DELEGATE = "DELEGATE";

    private final StringRedisTemplate redis;
    private final AgentProperties props;
    private final TimeProvider time;

    public WorkerCallRepository(StringRedisTemplate redis, AgentProperties props, TimeProvider time) {
        this.redis = redis;
        this.props = props;
        this.time = time;
    }

    /** 호출 시작 기록. status=RUNNING, TTL 없음. */
    public void start(String callId, String workerId, String sessionId, String job) {
        String now = time.now().toString();
        Map<String, String> fields = new LinkedHashMap<>();
        fields.put("call_id", callId);
        fields.put("worker_id", workerId);
        fields.put("status", "RUNNING");
        fields.put("order_type", ORDER_TYPE_DELEGATE);
        fields.put("session_id", sessionId);
        fields.put("created_dt", now);
        fields.put("updated_dt", now);
        fields.put("job", job);
        redis.opsForHash().putAll(RedisKeys.workerCall(callId), fields);
    }

    /** 정상 완료. status=DONE 후 TTL 설정. 키가 없으면 아무것도 하지 않는다. */
    public void finish(String callId, long usedMs) {
        Map<String, String> fields = new LinkedHashMap<>();
        fields.put("status", "DONE");
        fields.put("job_used_time", String.valueOf(usedMs));
        complete(callId, fields);
    }

    /** 실패 처리. status=FAILED 후 TTL 설정. 키가 없으면 아무것도 하지 않는다. */
    public void markFailed(String callId, String reason, long usedMs) {
        Map<String, String> fields = new LinkedHashMap<>();
        fields.put("status", "FAILED");
        fields.put("job_used_time", String.valueOf(usedMs));
        fields.put("error_message", reason);
        complete(callId, fields);
    }

    /** 호출 기록 전체 조회. 없으면 빈 맵. */
    public Map<String, String> find(String callId) {
        Map<String, String> result = new LinkedHashMap<>();
        redis.opsForHash().entries(RedisKeys.workerCall(callId))
                .forEach((k, v) -> result.put((String) k, (String) v));
        return result;
    }

    private void complete(String callId, Map<String, String> fields) {
        String key = RedisKeys.workerCall(callId);
        if (!Boolean.TRUE.equals(redis.hasKey(key))) {
            return;
        }
        fields.put("updated_dt", time.now().toString());
        redis.opsForHash().putAll(key, fields);
        redis.expire(key, props.workerCall().ttlAfterFinish());
    }
}
