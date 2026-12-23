package com.personalagent.redis.repository;

import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;

import com.personalagent.chat.repository.ChatMessageRepository;
import com.personalagent.redis.support.RedisKeys;

/** chat_message seq 발급기. Redis 카운터가 사라져도 MySQL 최대 seq부터 이어서 발급한다. */
@Component
public class SeqGenerator {

    private final StringRedisTemplate redis;
    private final ChatMessageRepository chatMessageRepository;

    public SeqGenerator(StringRedisTemplate redis, ChatMessageRepository chatMessageRepository) {
        this.redis = redis;
        this.chatMessageRepository = chatMessageRepository;
    }

    /** 대화의 다음 seq. */
    public int nextSeq(Long chatId) {
        String key = RedisKeys.chatSeq(chatId);
        if (Boolean.FALSE.equals(redis.hasKey(key))) {
            int maxSeq = chatMessageRepository.findMaxSeq(chatId).orElse(0);
            redis.opsForValue().setIfAbsent(key, String.valueOf(maxSeq));
        }
        return redis.opsForValue().increment(key).intValue();
    }
}
