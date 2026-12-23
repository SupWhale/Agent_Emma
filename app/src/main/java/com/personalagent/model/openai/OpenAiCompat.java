package com.personalagent.model.openai;

import java.io.IOException;
import java.io.InterruptedIOException;
import java.util.Locale;
import java.util.function.Supplier;

import com.openai.errors.OpenAIIoException;
import com.openai.errors.OpenAIServiceException;
import com.openai.errors.SseException;
import com.personalagent.common.exception.AgentException;
import com.personalagent.common.exception.ErrorCode;
import com.personalagent.model.exception.ContextExceededException;
import com.personalagent.model.exception.ModelTimeoutException;
import com.personalagent.model.exception.ModelUnavailableException;

import tools.jackson.databind.json.JsonMapper;

/** OpenAI 호환 어댑터(스트리밍·비스트리밍) 공통: base URL, 이력 arguments 정리, 오류 변환. */
public final class OpenAiCompat {

    private static final JsonMapper JSON = JsonMapper.builder().build();

    private OpenAiCompat() {
    }

    /** 설정의 base-url(예: http://llama:8080)에 OpenAI SDK가 요구하는 /v1 경로를 붙인다. */
    public static String apiBaseUrl(String baseUrl) {
        String trimmed = baseUrl.endsWith("/") ? baseUrl.substring(0, baseUrl.length() - 1) : baseUrl;
        return trimmed.endsWith("/v1") ? trimmed : trimmed + "/v1";
    }

    /**
     * 이력의 arguments가 JSON 객체가 아니면 "{}"로 바꿔 보낸다.
     * llama-server의 채팅 템플릿은 arguments를 JSON으로 파싱하므로 잘못된 값이 있으면 요청 전체가 실패한다.
     * 저장된 원본은 변경하지 않는다.
     */
    public static String sanitizeArguments(String arguments) {
        if (arguments == null || arguments.isBlank()) {
            return "{}";
        }
        try {
            return JSON.readTree(arguments).isObject() ? arguments : "{}";
        } catch (RuntimeException e) {
            return "{}";
        }
    }

    /**
     * 모델 호출 예외 변환 (설계서 model-streaming-design.md 4.4).
     * 인터럽트는 REQUEST_TIMEOUT, 시간 초과는 ModelTimeoutException(timeoutMessage), 컨텍스트 초과는 ContextExceededException,
     * 연결 실패·5xx·스트림 중 오류 이벤트는 ModelUnavailableException, 그 외는 INTERNAL_ERROR.
     */
    public static RuntimeException translate(RuntimeException e, Supplier<String> timeoutMessage) {
        if (Thread.currentThread().isInterrupted()) {
            return new AgentException(ErrorCode.REQUEST_TIMEOUT, "모델 호출 중 중단되었습니다", e);
        }
        // OkHttp의 읽기·호출 시간 초과는 InterruptedIOException(SocketTimeoutException 포함)이다
        for (Throwable c = e; c != null; c = c.getCause()) {
            if (c instanceof InterruptedIOException) {
                return new ModelTimeoutException(timeoutMessage.get(), e);
            }
        }
        for (Throwable c = e; c != null; c = c.getCause()) {
            if (c instanceof OpenAIIoException || c instanceof IOException) {
                return new ModelUnavailableException("모델 서버 연결 실패: " + c.getMessage(), e);
            }
            if (c instanceof OpenAIServiceException se && isContextExceeded(se)) {
                return new ContextExceededException("모델 컨텍스트 초과: " + se.getMessage(), e);
            }
            // 스트림 중 error 이벤트: 상태 코드는 스트림 응답의 200이다
            if (c instanceof SseException se) {
                return new ModelUnavailableException("모델 서버 오류 이벤트: " + se.getMessage(), e);
            }
            if (c instanceof OpenAIServiceException se && se.statusCode() >= 500) {
                return new ModelUnavailableException("모델 서버 오류 응답: " + se.statusCode(), e);
            }
        }
        return new AgentException(ErrorCode.INTERNAL_ERROR, "모델 호출 실패: " + e.getMessage(), e);
    }

    /** llama-server의 컨텍스트 초과: HTTP 400(스트림 중이면 error 이벤트), type=exceed_context_size_error. */
    static boolean isContextExceeded(OpenAIServiceException e) {
        if (e.statusCode() != 400 && !(e instanceof SseException)) {
            return false;
        }
        if (e.type().filter("exceed_context_size_error"::equals).isPresent()) {
            return true;
        }
        String message = String.valueOf(e.getMessage()).toLowerCase(Locale.ROOT);
        return message.contains("exceeds the available context") || message.contains("context size");
    }
}
