package com.personalagent.chat.repository;

import java.util.Optional;

import org.springframework.data.jpa.repository.JpaRepository;

import com.personalagent.chat.entity.Chat;

/** chat 테이블 리포지토리. */
public interface ChatRepository extends JpaRepository<Chat, Long> {

    /** 사용자 소유의 대화 조회. */
    Optional<Chat> findByPidAndUserId(Long pid, String userId);
}
