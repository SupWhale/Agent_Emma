package com.personalagent.skill.dto;

/**
 * 스킬 원문: {@code .agents/skills/<dir>/SKILL.md}의 폴더 이름과 내용. pa가 session.start·host.register로 보내거나
 * 서버가 작업 공간에서 읽는다.
 */
public record SkillSource(String dir, String content) {}
