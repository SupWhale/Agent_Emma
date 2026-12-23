package com.personalagent.model.support;

import java.util.regex.Pattern;

/**
 * 모델이 도구 호출 문법을 텍스트로 내보낸 경우(모델 서버가 도구 호출로 해석하지 못함) 답변에서 제거한다.
 * 예: Gemma {@code <|tool_call>call:file_edit{...}<tool_call|>}, Hermes·Qwen {@code <tool_call>...</tool_call>}.
 * 닫는 표시가 없으면 끝까지 제거한다.
 */
public final class ToolCallMarkup {

    private static final Pattern[] PATTERNS = {
        Pattern.compile("<\\|tool_call>.*?(<tool_call\\|>|\\z)", Pattern.DOTALL),
        Pattern.compile("<\\|tool_response>.*?(<tool_response\\|>|\\z)", Pattern.DOTALL),
        Pattern.compile("<tool_call>.*?(</tool_call>|\\z)", Pattern.DOTALL),
    };

    private ToolCallMarkup() {
    }

    /** 도구 호출 문법을 지운 텍스트. null이면 null. */
    public static String strip(String text) {
        if (text == null) {
            return null;
        }
        String result = text;
        for (Pattern p : PATTERNS) {
            result = p.matcher(result).replaceAll("");
        }
        return result.equals(text) ? text : result.strip();
    }
}
