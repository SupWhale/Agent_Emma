package com.personalagent.model.dto;

/**
 * 대화 메시지 역할. NOTICE는 요청 없이 생긴 알림(백그라운드 명령의 끝, 예약 작업 결과)으로, 이력 화면에만 assistant 답처럼
 * 보이고 모델에는 보내지 않는다 (background-schedule-design.md 2.3·3.5).
 */
public enum Role { USER, ASSISTANT, TOOL, NOTICE }
