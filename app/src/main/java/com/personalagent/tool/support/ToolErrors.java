package com.personalagent.tool.support;

import java.util.Optional;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

/** 도구 오류 결과 JSON 생성. 형식: {"error": code, "message": message} */
public final class ToolErrors {

    private static final ObjectMapper MAPPER = JsonMapper.builder().build();

    private ToolErrors() {
    }

    /** 오류 결과 JSON 문자열. */
    public static String of(String code, String message) {
        return MAPPER.createObjectNode()
                .put("error", code)
                .put("message", message)
                .toString();
    }

    /**
     * 승인되지 않은 작업의 결과. 모델이 실행된 것으로 오해하지 않도록 "실행하지 않았음"과 재시도 금지를 명시한다.
     *
     * @param why 예: "사용자가 승인하지 않아"
     */
    public static String rejected(String why) {
        return of("REJECTED", why + " 실행하지 않았습니다(변경 없음). "
                + "같은 목적의 작업을 다른 인자나 도구로 다시 시도하지 말고, 승인이 필요했다고 사용자에게 그대로 알리세요");
    }

    /**
     * MCP 작업에서 승인되지 않은 작업의 결과. 호출한 에이전트가 준 사유(또는 정책·시간 초과)를 그대로 전달한다.
     *
     * @param reason 예: "요청자가 승인하지 않았습니다: README 전체를 덮어쓰지 말 것"
     */
    public static String rejectedWithReason(String reason) {
        return of("REJECTED", reason + ". 이 작업은 실행되지 않았습니다(변경 없음). "
                + "같은 목적의 작업을 다른 인자나 도구로 다시 시도하지 말고, 거절 사유와 함께 결과에 보고하세요");
    }

    /**
     * MCP 작업에서 요청자가 승인하지 않고 고쳐서 다시 요청하라고 한 작업의 결과. 작업을 끝내지 않고 모델이 같은 단계를 고쳐 다시 시도한다.
     *
     * @param reason 요청자가 준 수정 방향
     */
    public static String revise(String reason) {
        return of("REVISE_REQUESTED", "요청자가 이 작업을 승인하지 않고 고쳐서 다시 요청하라고 했습니다: " + reason
                + ". 이 작업은 실행되지 않았습니다(변경 없음). 사유대로 인자를 고쳐 같은 단계를 다시 호출하세요");
    }

    /** 도구 결과가 오류 JSON이면 오류 코드. */
    public static Optional<String> codeOf(String result) {
        if (result == null || !result.startsWith("{")) {
            return Optional.empty();
        }
        try {
            JsonNode node = MAPPER.readTree(result);
            JsonNode error = node == null ? null : node.get("error");
            return error != null && error.isString() && node.has("message")
                    ? Optional.of(error.asString()) : Optional.empty();
        } catch (RuntimeException e) {
            return Optional.empty();
        }
    }
}
