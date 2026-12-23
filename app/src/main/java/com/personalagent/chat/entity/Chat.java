package com.personalagent.chat.entity;

import java.time.LocalDateTime;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Table;

/** 대화 1건. */
@Entity
@Table(name = "chat")
public class Chat {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long pid;

    @Column(name = "dt_up")
    private LocalDateTime dtUp;

    @Column(name = "create_dt", insertable = false, updatable = false)
    private LocalDateTime createDt;

    @Column(name = "user_id", nullable = false, length = 50)
    private String userId;

    @Column(name = "client_type", length = 20)
    private String clientType;

    @Column(name = "workspace_name", length = 100)
    private String workspaceName;

    @Column(name = "title", length = 100)
    private String title;

    @Column(name = "workspace_key", length = 64)
    private String workspaceKey;

    protected Chat() {
    }

    public Chat(String userId, LocalDateTime dtUp) {
        this(userId, dtUp, null, null);
    }

    public Chat(String userId, LocalDateTime dtUp, String clientType, String workspaceName) {
        this(userId, dtUp, clientType, workspaceName, null);
    }

    public Chat(String userId, LocalDateTime dtUp, String clientType, String workspaceName, String workspaceKey) {
        this.userId = userId;
        this.dtUp = dtUp;
        this.clientType = clientType;
        this.workspaceName = workspaceName;
        this.workspaceKey = workspaceKey;
    }

    public Long getPid() {
        return pid;
    }

    public LocalDateTime getDtUp() {
        return dtUp;
    }

    public LocalDateTime getCreateDt() {
        return createDt;
    }

    public String getUserId() {
        return userId;
    }

    /** 대화를 만든 클라이언트 유형 (web, cli). 이전 버전에서 만든 대화는 null. */
    public String getClientType() {
        return clientType;
    }

    /** cli 대화의 작업 디렉터리 이름. */
    public String getWorkspaceName() {
        return workspaceName;
    }

    /** 대화 제목 (첫 사용자 메시지). 메시지가 없으면 null. */
    public String getTitle() {
        return title;
    }

    /** cli 대화의 작업 디렉터리 식별 키 (호스트명+실제 경로 해시). */
    public String getWorkspaceKey() {
        return workspaceKey;
    }

    /** 제목이 없을 때만 설정한다. 공백을 하나로 합치고 100자로 자른다. */
    public boolean setTitleIfAbsent(String text) {
        if (title != null || text == null) {
            return false;
        }
        String t = text.replaceAll("\\s+", " ").strip();
        if (t.isEmpty()) {
            return false;
        }
        title = t.length() <= 100 ? t : t.substring(0, 100);
        return true;
    }

    /** 최종 수정 시각 갱신. */
    public void touch(LocalDateTime now) {
        this.dtUp = now;
    }
}
