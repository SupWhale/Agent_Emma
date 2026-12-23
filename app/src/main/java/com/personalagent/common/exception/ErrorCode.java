package com.personalagent.common.exception;

import com.personalagent.model.exception.ModelOutputLimitException;
import com.personalagent.model.exception.ModelTimeoutException;
import com.personalagent.model.exception.ModelUnavailableException;

/** 클라이언트에 전달하는 오류 코드. */
public enum ErrorCode {
    INVALID_MESSAGE("잘못된 메시지 형식입니다"),
    SESSION_NOT_STARTED("세션이 시작되지 않았습니다"),
    SESSION_ALREADY_STARTED("이미 세션이 시작되었습니다"),
    CHAT_NOT_FOUND("대화를 찾을 수 없습니다"),
    MODEL_NOT_FOUND("등록되지 않은 모델입니다"),
    BUSY("이전 요청을 처리 중입니다"),
    MODEL_UNAVAILABLE("모델 서버가 응답하지 않습니다"),
    MODEL_TIMEOUT("모델 응답이 너무 오래 멈춰 중단했습니다"),
    MODEL_OUTPUT_LIMIT("모델 응답이 출력 한도를 넘었습니다. 작업을 나눠 요청하세요"),
    LOOP_LIMIT("최대 반복 횟수를 초과했습니다"),
    COMMAND_FAILED("지정한 명령이 실패해 멈췄습니다"),
    REQUEST_TIMEOUT("요청 처리 시간이 초과되었습니다"),
    CANCELLED("요청이 취소되었습니다"),
    CONTEXT_EXCEEDED("대화가 너무 길어 모델이 처리할 수 없습니다. 새 대화를 시작하세요"),
    INVALID_ARGUMENT("잘못된 인자입니다"),
    TASK_NOT_FOUND("작업을 찾을 수 없습니다"),
    APPROVAL_NOT_FOUND("대기 중인 승인을 찾을 수 없습니다"),
    INTERRUPTED("서버 재시작으로 작업이 중단되었습니다"),
    CLIENT_NOT_CONNECTED("지정한 클라이언트가 연결되어 있지 않습니다"),
    CLIENT_NAME_TAKEN("같은 이름의 클라이언트가 이미 연결되어 있습니다"),
    CLIENT_REPLACED("같은 폴더의 새 연결로 바뀌어 이 연결을 닫습니다"),
    STEER_NOT_APPLIED("끼워 넣은 메시지를 반영하지 못했습니다"),
    INTERNAL_ERROR("내부 오류가 발생했습니다");

    private final String defaultMessage;

    ErrorCode(String defaultMessage) {
        this.defaultMessage = defaultMessage;
    }

    /** 기본 오류 메시지. */
    public String defaultMessage() {
        return defaultMessage;
    }

    /** 요청 처리 중 발생한 예외의 오류 코드. */
    public static ErrorCode of(Throwable t) {
        if (t instanceof AgentException ae) {
            return ae.code();
        }
        if (t instanceof ModelTimeoutException) {
            return MODEL_TIMEOUT;
        }
        if (t instanceof ModelUnavailableException) {
            return MODEL_UNAVAILABLE;
        }
        if (t instanceof ModelOutputLimitException) {
            return MODEL_OUTPUT_LIMIT;
        }
        return INTERNAL_ERROR;
    }

    /**
     * 클라이언트에 보낼 오류 메시지. INTERNAL_ERROR가 아닌 AgentException과 모델 시간 초과·출력 한도는 예외 메시지,
     * 그 밖은 기본 문구 (내부 정보가 나가지 않게).
     */
    public static String messageOf(Throwable t) {
        ErrorCode code = of(t);
        boolean specific = (t instanceof AgentException && code != INTERNAL_ERROR)
                || t instanceof ModelTimeoutException || t instanceof ModelOutputLimitException;
        return specific && t.getMessage() != null && !t.getMessage().isBlank() ? t.getMessage() : code.defaultMessage();
    }
}
