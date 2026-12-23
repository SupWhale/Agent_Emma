package com.personalagent.model.dto;

/** 모델이 요청한 도구 호출. argumentsJson은 모델이 생성한 원본 JSON 문자열. */
public record ToolCallRequest(String id, String name, String argumentsJson) {
}
