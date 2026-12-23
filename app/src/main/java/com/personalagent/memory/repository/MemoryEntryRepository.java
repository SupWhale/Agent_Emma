package com.personalagent.memory.repository;

import java.util.List;

import org.springframework.data.jpa.repository.JpaRepository;

import com.personalagent.memory.entity.MemoryEntry;

/** memory_entry 리포지토리. */
public interface MemoryEntryRepository extends JpaRepository<MemoryEntry, Long> {

    /** 사용자·대상의 항목 (더한 순서). */
    List<MemoryEntry> findByUserIdAndTargetOrderByPidAsc(String userId, String target);
}
