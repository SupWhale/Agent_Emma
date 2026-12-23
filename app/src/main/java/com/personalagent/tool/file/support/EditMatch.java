package com.personalagent.tool.file.support;

import java.util.ArrayList;
import java.util.List;

import com.personalagent.tool.exception.ToolFailureException;

/**
 * file_edit의 old_str 맞추기 (docs/design/tool-results-design.md 4.1)와 끼워 넣기(insert_after·insert_before,
 * docs/feedback/10_엠마_피드백_데스크톱앱.md 5.1-1). pa의 cli/src/tools/editmatch.js와 같은 규칙이며,
 * 두 쪽 결과는 cli/test/fixtures/edit-match.json·edit-insert.json으로 맞춘다. text·oldStr·newStr은 LF로 정규화된 문자열.
 * 정확히 맞는 곳이 없으면 줄 끝 공백·일정한 들여쓰기 차이만 다른 곳이 정확히 1곳일 때 거기에 적용한다.
 *
 * @param first   실제로 바뀌는 부분의 시작 위치 (끼워 넣기면 넣는 자리, 줄의 처음)
 * @param oldStr  실제로 바뀌는 기존 부분 (공백을 무시했으면 파일의 그 줄들, 끼워 넣기면 "")
 * @param newStr  실제로 들어가는 부분 (공백을 무시했으면 파일 들여쓰기에 맞춘 줄들, 끼워 넣기면 넣는 줄들)
 * @param mode    exact 또는 whitespace (끼워 넣기면 기준 문자열을 맞춘 방식)
 * @param line    적용한 줄 번호 (1부터, 끼워 넣기면 넣은 첫 줄)
 * @param warning 공백을 무시하고 맞췄을 때의 미리보기 경고 (pa와 같은 문장, 아니면 null)
 */
public record EditMatch(int first, String oldStr, String newStr, String updated, String mode, int line,
                        String warning) {

    public static final String EXACT = "exact";
    public static final String WHITESPACE = "whitespace";

    /** 메시지에 쓰는 인자 이름과 조사. */
    private record Field(String subject, String with) {}

    private static final Field OLD_STR = new Field("old_str이", "old_str과");
    private static final Field INSERT_AFTER = new Field("insert_after가", "insert_after와");
    private static final Field INSERT_BEFORE = new Field("insert_before가", "insert_before와");

    public static EditMatch find(String text, String oldStr, String newStr) {
        return find(text, oldStr, newStr, OLD_STR);
    }

    private static EditMatch find(String text, String oldStr, String newStr, Field field) {
        int first = text.indexOf(oldStr);
        if (first >= 0) {
            if (text.indexOf(oldStr, first + oldStr.length()) >= 0) {
                throw new ToolFailureException("EDIT_MATCH_ERROR", field.subject() + " 2회 이상 일치합니다. 더 긴 문자열로 지정하세요");
            }
            return new EditMatch(first, oldStr, newStr,
                    text.substring(0, first) + newStr + text.substring(first + oldStr.length()), EXACT, lineOf(text, first),
                    null);
        }
        EditMatch fuzzy = whitespace(text, oldStr, newStr, field);
        if (fuzzy != null) {
            return fuzzy;
        }
        throw new ToolFailureException("EDIT_MATCH_ERROR", field.with() + " 일치하는 부분이 없습니다");
    }

    /**
     * 끼워 넣기: anchor를 old_str과 같은 규칙(정확히 1곳, 없으면 공백 무시)으로 찾고, after면 anchor가 끝나는 줄 다음에,
     * 아니면 anchor가 시작하는 줄 앞에 content를 줄 단위로 넣는다. 기존 줄은 바꾸지 않는다.
     * content의 앞뒤 줄바꿈 하나씩은 무시한다(줄 단위로 넣으므로). 줄바꿈 없이 끝나는 파일의 끝에 넣으면 그 모양을 유지한다.
     */
    public static EditMatch insert(String text, String anchor, String content, boolean after) {
        Field field = after ? INSERT_AFTER : INSERT_BEFORE;
        if (anchor.isBlank()) {
            throw new ToolFailureException("INVALID_ARGUMENTS", (after ? "insert_after" : "insert_before")
                    + "에는 기준이 될 줄의 내용을 주세요(비어 있거나 공백뿐입니다)");
        }
        String lines = core(content);
        if (lines.isEmpty()) {
            throw new ToolFailureException("INVALID_ARGUMENTS", "넣을 줄(new_str)이 비어 있습니다");
        }
        EditMatch at = find(text, anchor, anchor, field);
        // 줄 위치는 기준 문자열 앞뒤의 줄바꿈을 빼고 정한다
        int start = at.first();
        int end = start + at.oldStr().length();
        while (start < end && text.charAt(start) == '\n') {
            start++;
        }
        while (end > start && text.charAt(end - 1) == '\n') {
            end--;
        }
        int pos;
        if (after) {
            int nl = text.indexOf('\n', end);
            pos = nl < 0 ? text.length() : nl + 1;
        } else {
            pos = text.lastIndexOf('\n', start - 1) + 1;
        }
        boolean unterminatedEnd = pos == text.length() && !text.isEmpty() && !text.endsWith("\n");
        String inserted = unterminatedEnd ? "\n" + lines : lines + "\n";
        return new EditMatch(pos, "", inserted, text.substring(0, pos) + inserted + text.substring(pos), at.mode(),
                lineOf(text, pos) + (unterminatedEnd ? 1 : 0), at.warning());
    }

    private static int lineOf(String text, int index) {
        int n = 1;
        for (int i = 0; i < index; i++) {
            if (text.charAt(i) == '\n') {
                n++;
            }
        }
        return n;
    }

    /** 앞뒤 줄바꿈 하나씩을 뺀 문자열. */
    private static String core(String s) {
        String t = s;
        if (t.startsWith("\n")) {
            t = t.substring(1);
        }
        if (t.endsWith("\n")) {
            t = t.substring(0, t.length() - 1);
        }
        return t;
    }

    private static String indentOf(String line) {
        int i = 0;
        while (i < line.length() && (line.charAt(i) == ' ' || line.charAt(i) == '\t')) {
            i++;
        }
        return line.substring(0, i);
    }

    private static boolean blank(String line) {
        return line.strip().isEmpty();
    }

    private static List<String> lines(String s) {
        List<String> out = new ArrayList<>();
        int start = 0;
        for (int i = 0; i < s.length(); i++) {
            if (s.charAt(i) == '\n') {
                out.add(s.substring(start, i));
                start = i + 1;
            }
        }
        out.add(s.substring(start));
        return out;
    }

    /** 들여쓰기 변환: 파일 쪽 a, old_str 쪽 b. */
    private record Indent(String a, String b) {}

    private static Indent alignAt(List<String> fileLines, int i, List<String> oldLines) {
        int base = -1;
        for (int k = 0; k < oldLines.size(); k++) {
            String o = oldLines.get(k);
            String f = fileLines.get(i + k);
            if (blank(o)) {
                if (!blank(f)) {
                    return null;
                }
                continue;
            }
            if (!f.strip().equals(o.strip())) {
                return null;
            }
            if (base < 0 || indentOf(o).length() < indentOf(oldLines.get(base)).length()) {
                base = k;
            }
        }
        if (base < 0) {
            return null;
        }
        String b = indentOf(oldLines.get(base));
        String a = indentOf(fileLines.get(i + base));
        for (int k = 0; k < oldLines.size(); k++) {
            if (blank(oldLines.get(k))) {
                continue;
            }
            String oi = indentOf(oldLines.get(k));
            if (!oi.startsWith(b) || !indentOf(fileLines.get(i + k)).equals(a + oi.substring(b.length()))) {
                return null;
            }
        }
        return new Indent(a, b);
    }

    private static EditMatch whitespace(String text, String oldStr, String newStr, Field field) {
        List<String> oldLines = lines(core(oldStr));
        if (oldLines.stream().allMatch(EditMatch::blank)) {
            return null;
        }
        List<String> fileLines = lines(text);
        int[] starts = new int[fileLines.size()];
        int pos = 0;
        for (int k = 0; k < fileLines.size(); k++) {
            starts[k] = pos;
            pos += fileLines.get(k).length() + 1;
        }
        int foundAt = -1;
        Indent indent = null;
        for (int i = 0; i + oldLines.size() <= fileLines.size(); i++) {
            Indent m = alignAt(fileLines, i, oldLines);
            if (m != null) {
                if (foundAt >= 0) {
                    throw new ToolFailureException("EDIT_MATCH_ERROR",
                            field.with() + " 정확히 같은 곳은 없고, 공백을 무시하면 2곳 이상과 맞습니다. 더 긴 문자열로 지정하세요");
                }
                foundAt = i;
                indent = m;
            }
        }
        if (foundAt < 0) {
            return null;
        }
        int last = foundAt + oldLines.size() - 1;
        int blockStart = starts[foundAt];
        int blockEnd = starts[last] + fileLines.get(last).length();
        String warning = field.with() + " 정확히 같은 곳이 없어 공백·들여쓰기 차이를 무시하고 " + (foundAt + 1)
                + "번째 줄에 맞췄습니다. diff를 확인하세요";
        String newCore = core(newStr);
        if (newCore.isEmpty()) {
            // 그 줄들을 줄바꿈까지 지운다 (파일 끝 줄이면 앞의 줄바꿈을)
            int start = blockStart;
            int end = blockEnd;
            if (end < text.length()) {
                end++;
            } else if (start > 0) {
                start--;
            }
            return new EditMatch(start, text.substring(start, end), "", text.substring(0, start) + text.substring(end),
                    WHITESPACE, foundAt + 1, warning);
        }
        List<String> out = new ArrayList<>();
        for (String l : lines(newCore)) {
            if (blank(l)) {
                out.add("");
            } else if (l.startsWith(indent.b())) {
                out.add(indent.a() + l.substring(indent.b().length()));
            } else {
                throw new ToolFailureException("EDIT_MATCH_ERROR", field.with() + " 정확히 같은 곳이 없고, 공백을 무시해 맞춘 곳에 "
                        + "new_str의 들여쓰기를 맞출 수 없습니다. 파일의 들여쓰기를 그대로 복사해 다시 지정하세요");
            }
        }
        String replacement = String.join("\n", out);
        return new EditMatch(blockStart, text.substring(blockStart, blockEnd), replacement,
                text.substring(0, blockStart) + replacement + text.substring(blockEnd), WHITESPACE, foundAt + 1, warning);
    }
}
