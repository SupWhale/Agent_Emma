package com.personalagent.tool.support;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * 승인 미리보기용 줄 단위 통합 diff와 file_edit·file_write 경고. CLI(cli/src/tools/diff.js, check.js)와 같은 규칙이다.
 * 앞뒤 공통 줄을 먼저 덜어 내고 가운데만 LCS로 비교한다. 가운데가 너무 크면 가운데 전체를 지우고 넣은 것으로 본다.
 */
public final class TextDiff {

    public static final int CONTEXT_LINES = 3;
    private static final long MAX_CELLS = 2_000_000;
    private static final int SAMPLE_CHARS = 80;

    /** 실제 코드 대신 들어간 것으로 보이는 줄: "...", "… (rest of the function)", "// existing code", "(이하 생략)" 등. */
    private static final Pattern PLACEHOLDER = Pattern.compile(String.join("|",
            "^\\s*(?:(?://|#|;|--|/\\*+|\\*|<!--|')\\s*)?(?:\\.{3}|…)(?![\\w$\\[{(.])",
            "\\b(?:rest of (?:the )?(?:code|function|file|class|method|script)|existing code|remaining code|unchanged code)\\b",
            "(?:이하|나머지|기존)\\s*(?:코드\\s*)?(?:생략|동일|그대로)"), Pattern.CASE_INSENSITIVE);

    /** 편집 한 줄: op는 ' '(그대로), '-'(지움), '+'(넣음). */
    record Op(char op, String line) {}

    private TextDiff() {
    }

    /** 줄 목록. 끝의 줄바꿈 하나는 줄로 세지 않는다. */
    static List<String> splitLines(String text) {
        if (text.isEmpty()) {
            return List.of();
        }
        List<String> lines = new ArrayList<>(Arrays.asList(text.split("\n", -1)));
        if (lines.getLast().isEmpty()) {
            lines.removeLast();
        }
        return lines;
    }

    static List<Op> diffLines(List<String> a, List<String> b) {
        int start = 0;
        while (start < a.size() && start < b.size() && a.get(start).equals(b.get(start))) {
            start++;
        }
        int endA = a.size();
        int endB = b.size();
        while (endA > start && endB > start && a.get(endA - 1).equals(b.get(endB - 1))) {
            endA--;
            endB--;
        }
        List<Op> ops = new ArrayList<>();
        a.subList(0, start).forEach(l -> ops.add(new Op(' ', l)));
        ops.addAll(middle(a.subList(start, endA), b.subList(start, endB)));
        a.subList(endA, a.size()).forEach(l -> ops.add(new Op(' ', l)));
        return ops;
    }

    private static List<Op> middle(List<String> a, List<String> b) {
        int n = a.size();
        int m = b.size();
        List<Op> ops = new ArrayList<>();
        if (n == 0 || m == 0 || (long) n * m > MAX_CELLS) {
            a.forEach(l -> ops.add(new Op('-', l)));
            b.forEach(l -> ops.add(new Op('+', l)));
            return ops;
        }
        int w = m + 1;
        int[] lcs = new int[(n + 1) * w];
        for (int i = n - 1; i >= 0; i--) {
            for (int j = m - 1; j >= 0; j--) {
                lcs[i * w + j] = a.get(i).equals(b.get(j)) ? lcs[(i + 1) * w + j + 1] + 1
                        : Math.max(lcs[(i + 1) * w + j], lcs[i * w + j + 1]);
            }
        }
        int i = 0;
        int j = 0;
        while (i < n && j < m) {
            if (a.get(i).equals(b.get(j))) {
                ops.add(new Op(' ', a.get(i)));
                i++;
                j++;
            } else if (lcs[(i + 1) * w + j] >= lcs[i * w + j + 1]) {
                ops.add(new Op('-', a.get(i++)));
            } else {
                ops.add(new Op('+', b.get(j++)));
            }
        }
        while (i < n) {
            ops.add(new Op('-', a.get(i++)));
        }
        while (j < m) {
            ops.add(new Op('+', b.get(j++)));
        }
        return ops;
    }

    /** 통합 diff 문자열. 바뀐 것이 없으면 "". oldText가 null이면 새 파일(--- /dev/null). */
    public static String unified(String oldText, String newText, String path) {
        List<Op> ops = diffLines(splitLines(oldText == null ? "" : oldText), splitLines(newText));
        List<Integer> changed = new ArrayList<>();
        for (int k = 0; k < ops.size(); k++) {
            if (ops.get(k).op() != ' ') {
                changed.add(k);
            }
        }
        boolean eolChanged = oldText != null && !oldText.isEmpty() && !newText.isEmpty()
                && oldText.endsWith("\n") != newText.endsWith("\n");
        if (changed.isEmpty() && !eolChanged) {
            return "";
        }
        StringBuilder out = new StringBuilder();
        out.append(oldText == null ? "--- /dev/null" : "--- a/" + path).append('\n');
        out.append("+++ b/").append(path).append('\n');
        List<int[]> groups = new ArrayList<>();
        for (int k : changed) {
            int[] last = groups.isEmpty() ? null : groups.getLast();
            if (last != null && k - last[1] <= CONTEXT_LINES * 2 + 1) {
                last[1] = k;
            } else {
                groups.add(new int[] {k, k});
            }
        }
        int[] oldNo = new int[ops.size()];
        int[] newNo = new int[ops.size()];
        int o = 1;
        int n = 1;
        for (int k = 0; k < ops.size(); k++) {
            oldNo[k] = o;
            newNo[k] = n;
            if (ops.get(k).op() != '+') {
                o++;
            }
            if (ops.get(k).op() != '-') {
                n++;
            }
        }
        for (int[] g : groups) {
            int from = Math.max(0, g[0] - CONTEXT_LINES);
            int to = Math.min(ops.size() - 1, g[1] + CONTEXT_LINES);
            List<Op> slice = ops.subList(from, to + 1);
            long oldCount = slice.stream().filter(x -> x.op() != '+').count();
            long newCount = slice.stream().filter(x -> x.op() != '-').count();
            out.append("@@ -").append(oldCount == 0 ? oldNo[from] - 1 : oldNo[from]).append(',').append(oldCount)
                    .append(" +").append(newCount == 0 ? newNo[from] - 1 : newNo[from]).append(',').append(newCount)
                    .append(" @@\n");
            slice.forEach(x -> out.append(x.op()).append(x.line()).append('\n'));
        }
        if (eolChanged) {
            out.append(newText.endsWith("\n") ? "\\ 파일 끝에 줄바꿈이 추가됩니다" : "\\ 파일 끝의 줄바꿈이 없어집니다")
                    .append('\n');
        }
        return out.toString();
    }

    /** 줄의 이름: 앞의 공백·기호를 뺀 뒤 처음 나오는 식별자(점으로 이은 것 포함). */
    private static final Pattern LINE_KEY = Pattern.compile("^[^\\p{L}\\p{N}_$]*([\\p{L}\\p{N}_$]+(?:\\.[\\p{L}\\p{N}_$]+)*)");

    /**
     * file_edit 경고 (검토자가 놓치기 쉬운 실수): old_str 바로 앞·뒤 줄을 new_str에 다시 넣어 생기는 중복,
     * 지워지는 기존 줄, 들여쓰기만 바뀐 줄, 자리표시자. oldStr이 비었으면 끼워 넣기(first는 넣는 자리, 줄의 처음)다.
     *
     * @param original 수정 전 파일 내용 (LF)
     * @param first    old_str이 일치한 위치
     */
    public static List<String> editWarnings(String original, int first, String oldStr, String newStr) {
        List<String> warnings = new ArrayList<>();
        boolean insert = oldStr.isEmpty();
        String place = insert ? "넣는 자리" : "old_str";
        int end = first + oldStr.length();
        List<String> oldLines = coreLines(oldStr);
        List<String> newLines = coreLines(newStr);

        List<String> following = null;
        if (oldStr.endsWith("\n") || (insert && end < original.length())) {
            following = List.of(original.substring(end).split("\n", -1));
        } else if (end == original.length()) {
            following = List.of();
        } else if (original.charAt(end) == '\n') {
            following = List.of(original.substring(end + 1).split("\n", -1));
        }
        if (following != null) {
            for (int k = Math.min(5, Math.min(newLines.size(), following.size())); k >= 1; k--) {
                List<String> tail = newLines.subList(newLines.size() - k, newLines.size());
                if (tail.equals(following.subList(0, k)) && !tail(oldLines, k).equals(tail) && significant(tail)) {
                    warnings.add("new_str 끝 " + k + "줄이 " + place + " 바로 뒤의 기존 줄과 같아, 적용하면 중복됩니다: `"
                            + sample(tail.getFirst()) + "`");
                    break;
                }
            }
        }
        List<String> preceding = null;
        String before = original.substring(0, first);
        if (insert) {
            // 넣는 자리 앞의 줄들 (줄바꿈 없이 끝나는 파일 끝에 넣으면 마지막 줄까지)
            preceding = before.isEmpty() ? List.of() : List.of((before.endsWith("\n")
                    ? before.substring(0, before.length() - 1) : before).split("\n", -1));
        } else if (oldStr.startsWith("\n")) {
            preceding = before.isEmpty() ? List.of() : List.of(before.split("\n", -1));
        } else if (first == 0) {
            preceding = List.of();
        } else if (before.endsWith("\n")) {
            preceding = List.of(before.substring(0, before.length() - 1).split("\n", -1));
        }
        if (preceding != null) {
            for (int k = Math.min(5, Math.min(newLines.size(), preceding.size())); k >= 1; k--) {
                List<String> head = newLines.subList(0, k);
                if (head.equals(preceding.subList(preceding.size() - k, preceding.size()))
                        && !oldLines.subList(0, Math.min(k, oldLines.size())).equals(head) && significant(head)) {
                    warnings.add("new_str 앞 " + k + "줄이 " + place + " 바로 앞의 기존 줄과 같아, 적용하면 중복됩니다: `"
                            + sample(head.getFirst()) + "`");
                    break;
                }
            }
        }

        List<Op> ops = diffLines(oldLines, newLines);
        if (!newLines.isEmpty()) {
            // 지워지는 줄: new_str 어디에도 없고, 같은 바뀐 묶음의 새 줄 중 같은 이름(lineKey)으로 시작하는 줄도 없는 줄.
            // 이름이 같으면 고친 줄로 본다. 다른 이름의 줄들로 바뀌면 끼워 넣기를 바꾸기로 한 실수일 수 있어 알린다.
            // 한 줄을 한 줄로 바꾼 묶음은 흔한 정상 수정과 모양이 같아 알리지 않는다(diff로 보임)
            Set<String> kept = new HashSet<>();
            newLines.forEach(l -> kept.add(l.strip()));
            List<String> removed = new ArrayList<>();
            for (int i = 0; i < ops.size();) {
                if (ops.get(i).op() == ' ') {
                    i++;
                    continue;
                }
                int j = i;
                while (j < ops.size() && ops.get(j).op() != ' ') {
                    j++;
                }
                List<String> del = ops.subList(i, j).stream().filter(o -> o.op() == '-' && !o.line().isBlank())
                        .map(Op::line).toList();
                List<String> add = ops.subList(i, j).stream().filter(o -> o.op() == '+' && !o.line().isBlank())
                        .map(Op::line).toList();
                if (!(del.size() == 1 && add.size() == 1)) {
                    Set<String> addedKeys = new HashSet<>();
                    add.forEach(l -> addedKeys.add(lineKey(l)));
                    del.stream().filter(l -> !kept.contains(l.strip()) && !addedKeys.contains(lineKey(l)))
                            .forEach(removed::add);
                }
                i = j;
            }
            if (!removed.isEmpty()) {
                warnings.add("old_str에 있던 줄 " + removed.size() + "개가 new_str에서 빠져 지워집니다: " + samples(removed));
            }
        }
        List<String> indent = new ArrayList<>();
        for (int i = 0; i < ops.size();) {
            if (ops.get(i).op() == ' ') {
                i++;
                continue;
            }
            int j = i;
            while (j < ops.size() && ops.get(j).op() != ' ') {
                j++;
            }
            List<String> add = ops.subList(i, j).stream().filter(x -> x.op() == '+').map(Op::line).toList();
            for (Op d : ops.subList(i, j)) {
                if (d.op() == '-' && !d.line().isBlank()
                        && add.stream().anyMatch(a -> !a.equals(d.line()) && a.strip().equals(d.line().strip()))) {
                    indent.add(d.line());
                }
            }
            i = j;
        }
        if (!indent.isEmpty()) {
            warnings.add("들여쓰기만 바뀐 줄 " + indent.size() + "개: " + samples(indent));
        }
        warnings.addAll(placeholderWarnings(newLines, oldLines));
        return warnings;
    }

    /** file_write 경고: 기존 파일 통째 덮어쓰기, 줄바꿈 없는 파일에 이어 쓰기, 자리표시자. previous가 null이면 새 파일. */
    public static List<String> writeWarnings(String previous, String content, boolean append) {
        List<String> warnings = new ArrayList<>();
        if (append) {
            if (previous != null && !previous.isEmpty() && !previous.endsWith("\n")) {
                warnings.add("기존 파일이 줄바꿈으로 끝나지 않아, 이어 쓴 첫 줄이 기존 마지막 줄에 붙습니다");
            }
        } else if (previous != null && !previous.isEmpty()) {
            warnings.add("기존 파일(" + previous.split("\n", -1).length + "줄)을 통째로 덮어씁니다(→ "
                    + content.split("\n", -1).length + "줄). 일부만 바꾸는 것이면 file_edit가 맞습니다");
        }
        warnings.addAll(placeholderWarnings(List.of(content.split("\n", -1)),
                previous == null ? List.of() : List.of(previous.split("\n", -1))));
        return warnings;
    }

    private static List<String> placeholderWarnings(List<String> lines, List<String> existing) {
        Set<String> known = new HashSet<>();
        existing.forEach(l -> known.add(l.strip()));
        return lines.stream().filter(l -> PLACEHOLDER.matcher(l).find() && !known.contains(l.strip())).findFirst()
                .map(l -> List.of("자리표시자로 보이는 줄이 있습니다(실제 코드가 지워질 수 있음): `" + sample(l) + "`"))
                .orElse(List.of());
    }

    /** 줄의 이름 (예: "  openFolder: () => …" → openFolder, "mainWindow.loadFile(…)" → mainWindow.loadFile). 없으면 줄 전체. */
    static String lineKey(String line) {
        String t = line.strip();
        java.util.regex.Matcher m = LINE_KEY.matcher(t);
        return m.find() ? m.group(1) : t;
    }

    /** 앞뒤 줄바꿈 하나씩을 뺀 줄 목록. */
    private static List<String> coreLines(String s) {
        String t = s.startsWith("\n") ? s.substring(1) : s;
        t = t.endsWith("\n") ? t.substring(0, t.length() - 1) : t;
        return t.isEmpty() ? List.of() : List.of(t.split("\n", -1));
    }

    private static List<String> tail(List<String> lines, int k) {
        return lines.subList(Math.max(0, lines.size() - k), lines.size());
    }

    private static boolean significant(List<String> lines) {
        return String.join("", lines).replaceAll("\\s", "").length() >= 6
                || (lines.size() >= 2 && lines.stream().anyMatch(l -> !l.isBlank()));
    }

    private static String sample(String line) {
        String t = line.strip();
        return t.length() <= SAMPLE_CHARS ? t : t.substring(0, SAMPLE_CHARS) + "…";
    }

    private static String samples(List<String> lines) {
        return String.join(", ", lines.stream().limit(3).map(l -> "`" + sample(l) + "`").toList());
    }
}
