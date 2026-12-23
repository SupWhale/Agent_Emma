package com.personalagent.common.support;

import java.time.Clock;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneId;

import org.springframework.stereotype.Component;

/** 현재 시각 제공자. 테스트에서 고정 시각으로 대체할 수 있다. */
@Component
public class TimeProvider {

    /** 저장 시각의 기준 시간대. */
    public static final ZoneId ZONE = ZoneId.of("Asia/Seoul");

    private final Clock clock;

    public TimeProvider() {
        this(Clock.system(ZONE));
    }

    public TimeProvider(Clock clock) {
        this.clock = clock;
    }

    /** 현재 시각 (Asia/Seoul 오프셋). */
    public OffsetDateTime now() {
        return OffsetDateTime.now(clock).atZoneSameInstant(ZONE).toOffsetDateTime();
    }

    /** 현재 시각 (DB 저장용 LocalDateTime, Asia/Seoul 기준). */
    public LocalDateTime nowLocal() {
        return now().toLocalDateTime();
    }
}
