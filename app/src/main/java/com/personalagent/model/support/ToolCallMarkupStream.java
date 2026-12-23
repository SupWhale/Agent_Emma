package com.personalagent.model.support;

/**
 * 스트리밍 답변에서 도구 호출 문법({@link ToolCallMarkup})을 걸러낸다. 여는 표시부터 닫는 표시까지는 내보내지 않고,
 * 조각 끝이 여는 표시의 앞부분일 수 있으면 그 부분은 다음 조각까지 보류한다. 스레드 안전하지 않다.
 */
public final class ToolCallMarkupStream {

    private static final String[][] PAIRS = {
        {"<|tool_call>", "<tool_call|>"},
        {"<|tool_response>", "<tool_response|>"},
        {"<tool_call>", "</tool_call>"},
    };

    private final StringBuilder pending = new StringBuilder();
    private String closer;

    /** 조각을 받아 지금 내보내도 되는 텍스트를 돌려준다 (없으면 빈 문자열). */
    public String accept(String delta) {
        pending.append(delta);
        StringBuilder out = new StringBuilder();
        while (true) {
            if (closer != null) {
                int end = pending.indexOf(closer);
                if (end < 0) {
                    // 닫는 표시가 조각 경계에 걸칠 수 있으므로 그 길이만큼 남긴다
                    int keep = Math.min(pending.length(), closer.length() - 1);
                    pending.delete(0, pending.length() - keep);
                    return out.toString();
                }
                pending.delete(0, end + closer.length());
                closer = null;
                continue;
            }
            int start = -1;
            String[] pair = null;
            for (String[] p : PAIRS) {
                int i = pending.indexOf(p[0]);
                if (i >= 0 && (start < 0 || i < start)) {
                    start = i;
                    pair = p;
                }
            }
            if (pair != null) {
                out.append(pending, 0, start);
                pending.delete(0, start + pair[0].length());
                closer = pair[1];
                continue;
            }
            int hold = partialOpener();
            out.append(pending, 0, pending.length() - hold);
            pending.delete(0, pending.length() - hold);
            return out.toString();
        }
    }

    /** pending 끝이 여는 표시의 앞부분과 겹치는 가장 긴 길이. */
    private int partialOpener() {
        int best = 0;
        for (String[] p : PAIRS) {
            String opener = p[0];
            for (int k = Math.min(opener.length() - 1, pending.length()); k > best; k--) {
                if (pending.substring(pending.length() - k).equals(opener.substring(0, k))) {
                    best = k;
                    break;
                }
            }
        }
        return best;
    }
}
