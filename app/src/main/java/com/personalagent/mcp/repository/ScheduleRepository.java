package com.personalagent.mcp.repository;

import java.util.List;
import java.util.Optional;

import org.springframework.data.jpa.repository.JpaRepository;

import com.personalagent.mcp.entity.Schedule;

/** schedule 리포지토리. */
public interface ScheduleRepository extends JpaRepository<Schedule, Long> {

    Optional<Schedule> findByUserIdAndName(String userId, String name);

    List<Schedule> findByUserIdOrderByNameAsc(String userId);
}
