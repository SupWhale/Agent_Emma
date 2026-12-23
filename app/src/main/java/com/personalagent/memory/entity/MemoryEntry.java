package com.personalagent.memory.entity;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Table;

/** 기억 항목 1개 (docs/design/memory-skills-design.md 4.1). */
@Entity
@Table(name = "memory_entry")
public class MemoryEntry {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long pid;

    @Column(name = "user_id", nullable = false, length = 50)
    private String userId;

    @Column(name = "target", nullable = false, length = 10)
    private String target;

    @Column(name = "content", nullable = false, length = 300)
    private String content;

    protected MemoryEntry() {
    }

    public MemoryEntry(String userId, String target, String content) {
        this.userId = userId;
        this.target = target;
        this.content = content;
    }

    public Long getPid() {
        return pid;
    }

    public String getTarget() {
        return target;
    }

    public String getContent() {
        return content;
    }

    public void setContent(String content) {
        this.content = content;
    }
}
