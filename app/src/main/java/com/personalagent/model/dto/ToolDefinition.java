package com.personalagent.model.dto;

/** 모델에 전달하는 도구 정의. inputSchemaJson은 JSON Schema 문자열. */
public record ToolDefinition(String name, String description, String inputSchemaJson) {
}
