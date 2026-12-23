package com.personalagent.mcp.entity;

import java.time.LocalDateTime;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Table;

/** 예약 작업 1개 (docs/design/background-schedule-design.md 3.3). 시각은 Asia/Seoul 기준 LocalDateTime. */
@Entity
@Table(name = "schedule")
public class Schedule {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long pid;

    @Column(name = "user_id", nullable = false, length = 50)
    private String userId;

    @Column(name = "name", nullable = false, length = 64)
    private String name;

    @Column(name = "cron", nullable = false, length = 100)
    private String cron;

    @Column(name = "spec_json", nullable = false, columnDefinition = "MEDIUMTEXT")
    private String specJson;

    @Column(name = "notify", nullable = false, length = 10)
    private String notify;

    @Column(name = "enabled", nullable = false)
    private boolean enabled;

    @Column(name = "chat_id", nullable = false)
    private Long chatId;

    @Column(name = "next_run_dt")
    private LocalDateTime nextRun;

    @Column(name = "last_run_dt")
    private LocalDateTime lastRun;

    @Column(name = "last_task_id", length = 64)
    private String lastTaskId;

    @Column(name = "last_status", length = 20)
    private String lastStatus;

    protected Schedule() {
    }

    public Schedule(String userId, String name, Long chatId) {
        this.userId = userId;
        this.name = name;
        this.chatId = chatId;
    }

    /** 등록·변경: 시간표와 요청을 바꾸고 다음 실행 시각을 다시 정한다. 최근 실행 기록은 그대로 둔다. */
    public void update(String cron, String specJson, String notify, boolean enabled, LocalDateTime nextRun) {
        this.cron = cron;
        this.specJson = specJson;
        this.notify = notify;
        this.enabled = enabled;
        this.nextRun = nextRun;
    }

    /** 실행을 시작함 (taskId가 null이면 시작하지 못함). */
    public void started(LocalDateTime at, String taskId, String status) {
        this.lastRun = at;
        this.lastTaskId = taskId;
        this.lastStatus = status;
    }

    public Long getPid() {
        return pid;
    }

    public String getName() {
        return name;
    }

    public String getCron() {
        return cron;
    }

    public String getSpecJson() {
        return specJson;
    }

    public String getNotify() {
        return notify;
    }

    public boolean isEnabled() {
        return enabled;
    }

    public Long getChatId() {
        return chatId;
    }

    public LocalDateTime getNextRun() {
        return nextRun;
    }

    public void setNextRun(LocalDateTime nextRun) {
        this.nextRun = nextRun;
    }

    public LocalDateTime getLastRun() {
        return lastRun;
    }

    public String getLastTaskId() {
        return lastTaskId;
    }

    public String getLastStatus() {
        return lastStatus;
    }

    public void setLastStatus(String lastStatus) {
        this.lastStatus = lastStatus;
    }
}
