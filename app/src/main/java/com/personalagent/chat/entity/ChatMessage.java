package com.personalagent.chat.entity;

import java.time.LocalDateTime;

import com.personalagent.model.dto.Role;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Table;

/** 대화 메시지 1건. 본문은 role별 JSON 형식(json_text)으로 보관한다. */
@Entity
@Table(name = "chat_message")
public class ChatMessage {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long pid;

    @Column(name = "mpid", nullable = false)
    private Long mpid;

    @Column(name = "seq", nullable = false)
    private int seq;

    @Enumerated(EnumType.STRING)
    @Column(name = "role", nullable = false, length = 20)
    private Role role;

    @Column(name = "sender_id", length = 50)
    private String senderId;

    @Column(name = "json_text", nullable = false, columnDefinition = "json")
    private String jsonText;

    @Column(name = "create_dt", insertable = false, updatable = false)
    private LocalDateTime createDt;

    protected ChatMessage() {
    }

    public ChatMessage(Long mpid, int seq, Role role, String senderId, String jsonText) {
        this.mpid = mpid;
        this.seq = seq;
        this.role = role;
        this.senderId = senderId;
        this.jsonText = jsonText;
    }

    public Long getPid() {
        return pid;
    }

    public Long getMpid() {
        return mpid;
    }

    public int getSeq() {
        return seq;
    }

    public Role getRole() {
        return role;
    }

    public String getSenderId() {
        return senderId;
    }

    public String getJsonText() {
        return jsonText;
    }

    public LocalDateTime getCreateDt() {
        return createDt;
    }
}
