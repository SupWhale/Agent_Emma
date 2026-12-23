package com.personalagent.tool.support;

import java.util.function.BiFunction;

/**
 * 긴 도구 출력 자르기. 빌드 오류·완료 표시처럼 끝에 나오는 줄이 남도록 앞 1/3과 뒤 2/3를 남기고 가운데를 뺀다.
 * CLI(cli/src/tools/limit.js)와 같은 규칙.
 */
public final class TextLimit {

    /** 셸 결과 JSON에서 출력 문자열을 뺀 부분의 여유 (키 이름, 종료 코드, 따옴표). */
    static final int RESULT_OVERHEAD = 120;

    private TextLimit() {
    }

    /** maxChars 이하면 그대로, 넘으면 앞 1/3 + 잘림 표시 + 뒤 2/3. */
    public static String headTail(String s, int maxChars) {
        if (s == null || s.length() <= maxChars) {
            return s;
        }
        int head = maxChars / 3;
        int tail = maxChars - head;
        // 서로게이트 쌍을 가르지 않는다
        if (head > 0 && Character.isHighSurrogate(s.charAt(head - 1))) {
            head--;
        }
        if (tail > 0 && Character.isLowSurrogate(s.charAt(s.length() - tail))) {
            tail--;
        }
        return s.substring(0, head) + marker(s.length() - head - tail) + s.substring(s.length() - tail);
    }

    /** 가운데에 넣는 잘림 표시. */
    public static String marker(long omittedChars) {
        return "\n...[truncated " + omittedChars + " chars]\n";
    }

    /**
     * stdout·stderr를 나눠 담은 결과가 maxChars 안에 들도록 각 출력의 길이를 정한다. 짧은 쪽이 남긴 자리는 긴 쪽이 쓴다.
     * JSON 이스케이프(줄바꿈, 역슬래시)로 길어지면 넘친 만큼 줄여 다시 만든다. 결과가 잘려 JSON이 깨지지 않게 하기 위함.
     *
     * @param render    (stdout 길이, stderr 길이) → 결과 문자열
     * @param outLength 자르지 않은 stdout 길이
     * @param errLength 자르지 않은 stderr 길이
     */
    public static String fit(BiFunction<Integer, Integer, String> render, long outLength, long errLength,
                             int maxChars) {
        int budget = Math.max(2, maxChars - RESULT_OVERHEAD);
        int err = (int) Math.min(errLength, Math.max(budget / 2, budget - Math.min(outLength, budget)));
        int out = budget - err;
        String result = render.apply(out, err);
        for (int i = 0; i < 10 && result.length() > maxChars && (out > 1 || err > 1); i++) {
            int over = result.length() - maxChars + 16;
            if (out >= err) {
                out = Math.max(1, out - over);
            } else {
                err = Math.max(1, err - over);
            }
            result = render.apply(out, err);
        }
        return result;
    }
}
