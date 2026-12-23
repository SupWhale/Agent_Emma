package com.personalagent.tool.support;

import java.util.List;
import java.util.Optional;

import tools.jackson.databind.JsonNode;

import com.personalagent.tool.exception.ToolFailureException;

/** 도구 인자 추출 도우미. 누락·형식 오류는 INVALID_ARGUMENTS로 실패시킨다. */
public final class ToolArgs {

    /** 모델이 인자 문자열에 흘린 제어 토큰 (Gemma 도구 호출 문법). 정상 코드에는 거의 나오지 않는 것만 둔다. */
    private static final List<String> CONTROL_TOKENS = List.of("<|\"|>", "<|tool_call>", "<tool_call|>",
            "<|tool_response>", "<tool_response|>", "<|turn>", "<turn|>", "<|channel>", "<channel|>",
            "<start_of_turn>", "<end_of_turn>");

    private ToolArgs() {
    }

    /** 인자의 문자열 값(중첩 포함)에 들어 있는 첫 제어 토큰. */
    public static Optional<String> controlToken(JsonNode node) {
        if (node == null) {
            return Optional.empty();
        }
        if (node.isString()) {
            String text = node.asString();
            return CONTROL_TOKENS.stream().filter(text::contains).findFirst();
        }
        for (JsonNode child : node) {
            Optional<String> found = controlToken(child);
            if (found.isPresent()) {
                return found;
            }
        }
        return Optional.empty();
    }

    /** 필수 문자열 인자. */
    public static String requiredString(JsonNode args, String name) {
        JsonNode v = args.get(name);
        if (v == null || !v.isString()) {
            throw new ToolFailureException("INVALID_ARGUMENTS", name + "(문자열)가 필요합니다");
        }
        return v.asString();
    }

    /** 선택 문자열 인자. 없으면 기본값. */
    public static String optionalString(JsonNode args, String name, String defaultValue) {
        JsonNode v = args.get(name);
        if (v == null || v.isNull()) {
            return defaultValue;
        }
        if (!v.isString()) {
            throw new ToolFailureException("INVALID_ARGUMENTS", name + "는 문자열이어야 합니다");
        }
        return v.asString();
    }

    /** 선택 불리언 인자. 없으면 기본값. */
    public static boolean optionalBoolean(JsonNode args, String name, boolean defaultValue) {
        JsonNode v = args.get(name);
        if (v == null || v.isNull()) {
            return defaultValue;
        }
        if (!v.isBoolean()) {
            throw new ToolFailureException("INVALID_ARGUMENTS", name + "는 true 또는 false여야 합니다");
        }
        return v.asBoolean();
    }

    /** 선택 정수 인자 (1 이상). 없으면 null. */
    public static Integer optionalPositiveInt(JsonNode args, String name) {
        JsonNode v = args.get(name);
        if (v == null || v.isNull()) {
            return null;
        }
        if (!v.canConvertToInt() || !v.isIntegralNumber() || v.asInt() < 1) {
            throw new ToolFailureException("INVALID_ARGUMENTS", name + "는 1 이상의 정수여야 합니다");
        }
        return v.asInt();
    }
}
