package com.personalagent.redis.repository;

import java.time.OffsetDateTime;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;

import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Repository;

import com.personalagent.common.support.TimeProvider;
import com.personalagent.config.AgentProperties;
import com.personalagent.redis.dto.ChatSession;
import com.personalagent.redis.support.RedisKeys;

/** {@code agent:session:{session_id}} Hash 접근. */
@Repository
public class ChatSessionRepository {

    private final StringRedisTemplate redis;
    private final AgentProperties props;
    private final TimeProvider time;

    public ChatSessionRepository(StringRedisTemplate redis, AgentProperties props, TimeProvider time) {
        this.redis = redis;
        this.props = props;
        this.time = time;
    }

    /** 세션 생성: 전체 필드 저장 후 TTL 설정. */
    public void create(ChatSession s) {
        String key = RedisKeys.session(s.sessionId());
        Map<String, String> fields = new LinkedHashMap<>();
        fields.put("session_id", s.sessionId());
        fields.put("chat_id", String.valueOf(s.chatId()));
        fields.put("created_dt", s.createdDt().toString());
        fields.put("user_id", s.userId());
        fields.put("model", s.model());
        fields.put("agent_id", s.agentId());
        fields.put("updated_dt", s.updatedDt().toString());
        redis.opsForHash().putAll(key, fields);
        redis.expire(key, props.session().ttl());
    }

    /** 세션 조회. 키가 없으면 empty. */
    public Optional<ChatSession> find(String sessionId) {
        Map<Object, Object> m = redis.opsForHash().entries(RedisKeys.session(sessionId));
        if (m.isEmpty()) {
            return Optional.empty();
        }
        return Optional.of(new ChatSession(
                (String) m.get("session_id"),
                Long.valueOf((String) m.get("chat_id")),
                OffsetDateTime.parse((String) m.get("created_dt")),
                (String) m.get("user_id"),
                (String) m.get("model"),
                (String) m.get("agent_id"),
                OffsetDateTime.parse((String) m.get("updated_dt"))));
    }

    /** 활동 기록: updated_dt 갱신과 TTL 연장. */
    public void touch(String sessionId) {
        String key = RedisKeys.session(sessionId);
        redis.opsForHash().put(key, "updated_dt", time.now().toString());
        redis.expire(key, props.session().ttl());
    }
}
