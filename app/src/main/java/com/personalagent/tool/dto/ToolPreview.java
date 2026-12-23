package com.personalagent.tool.dto;

import java.util.List;

/**
 * 위험 도구를 실행하지 않고 미리 확인한 결과 (MCP 승인 요청에 함께 보여 준다).
 *
 * @param diff          파일 변경의 통합 diff (파일 도구가 아니면 null)
 * @param diffTruncated diff가 길어 잘렸는지
 * @param warnings      검토할 점 (중복될 줄, 지워지는 줄, 없는 명령 등)
 * @param readOnly      셸 명령이 읽기 전용으로 판정됐는지 (판정하지 않았으면 null)
 * @param alwaysAllowed 작업 호스트가 그 PC·폴더의 항상 허용 목록에 있다고 알린 셸 명령인지
 */
public record ToolPreview(String diff, boolean diffTruncated, List<String> warnings, Boolean readOnly,
                          boolean alwaysAllowed) {

    /** 미리보기 diff 최대 길이. 넘으면 자르고 diffTruncated로 표시한다. */
    public static final int MAX_DIFF_CHARS = 40_000;

    public ToolPreview {
        warnings = warnings == null ? List.of() : List.copyOf(warnings);
    }

    public ToolPreview(String diff, boolean diffTruncated, List<String> warnings, Boolean readOnly) {
        this(diff, diffTruncated, warnings, readOnly, false);
    }

    /** 경고만 있는 미리보기 (셸 명령의 위험 경고 등). */
    public static ToolPreview ofWarnings(List<String> warnings) {
        return new ToolPreview(null, false, warnings, null);
    }

    /** 파일 변경 미리보기 (diff가 길면 자름). */
    public static ToolPreview ofDiff(String diff, List<String> warnings) {
        if (diff.length() <= MAX_DIFF_CHARS) {
            return new ToolPreview(diff, false, warnings, null);
        }
        return new ToolPreview(diff.substring(0, MAX_DIFF_CHARS) + "\n...", true, warnings, null);
    }

    /** 승인 없이 실행해도 되는 읽기 전용 명령으로 판정됐는지. */
    public boolean isReadOnly() {
        return Boolean.TRUE.equals(readOnly);
    }
}
