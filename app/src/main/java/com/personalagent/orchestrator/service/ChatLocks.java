package com.personalagent.orchestrator.service;

import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

import org.springframework.stereotype.Component;

/** 대화 단위 처리 잠금 (메모리). 같은 대화를 여러 연결·MCP 작업이 동시에 처리해 이력이 섞이는 것을 막는다. */
@Component
public class ChatLocks {

    private final Set<Long> locked = ConcurrentHashMap.newKeySet();

    /** 잠금 획득. 이미 처리 중이면 false. */
    public boolean tryLock(Long chatId) {
        return locked.add(chatId);
    }

    /** 잠금 해제. */
    public void unlock(Long chatId) {
        locked.remove(chatId);
    }

    /** 처리 중 여부. */
    public boolean isLocked(Long chatId) {
        return locked.contains(chatId);
    }
}
