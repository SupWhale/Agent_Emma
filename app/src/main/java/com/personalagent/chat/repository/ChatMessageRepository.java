package com.personalagent.chat.repository;

import java.util.Collection;
import java.util.List;
import java.util.Optional;

import org.springframework.data.domain.Limit;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import com.personalagent.chat.entity.ChatMessage;

/** chat_message 테이블 리포지토리. */
public interface ChatMessageRepository extends JpaRepository<ChatMessage, Long> {

    /** 대화의 전체 메시지를 seq 순으로 조회. */
    List<ChatMessage> findByMpidOrderBySeqAsc(Long mpid);

    /** 대화의 최근 메시지를 seq 역순으로 limit개까지 조회. */
    List<ChatMessage> findByMpidOrderBySeqDesc(Long mpid, Limit limit);

    /** 대화별 메시지 수. 결과 행은 [mpid, count]. */
    @Query("select m.mpid, count(m) from ChatMessage m where m.mpid in :mpids group by m.mpid")
    List<Object[]> countByMpids(@Param("mpids") Collection<Long> mpids);

    /** 대화의 최대 seq. 메시지가 없으면 empty. */
    @Query("select max(m.seq) from ChatMessage m where m.mpid = :mpid")
    Optional<Integer> findMaxSeq(@Param("mpid") Long mpid);
}
