package com.personalagent.tool.file.support;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

/**
 * 파일을 줄 단위로 읽어 한도(budget 글자) 안에서 보여 줄 부분 (docs/design/tool-results-design.md 5장).
 * pa의 cli/src/tools/readwindow.js와 같은 규칙이며, 두 쪽 결과는 cli/test/fixtures/file-read.json으로 맞춘다.
 * CRLF는 LF로. 일부만 담았으면 끝에 전체 줄 수와 다음 위치를 안내한다.
 */
public final class FileWindow {

    /** 안내 줄 자리 (도구 결과 한도에서 뺀다). */
    public static final int NOTE_RESERVE = 200;
    /** 줄 수를 세는 최대 바이트. 넘으면 "이상"으로 쓴다. */
    static final long MAX_SCAN_BYTES = 100L * 1024 * 1024;
    private static final int CHUNK = 64 * 1024;

    /** @param full 파일 전체를 담았는지 (안내 줄 없음) */
    public record Result(String text, boolean full) {}

    private FileWindow() {
    }

    /** @param limit 읽을 줄 수 (없으면 끝까지) */
    public static Result read(Path file, int offset, Integer limit, int budget) throws IOException {
        return read(file, offset, limit, budget, MAX_SCAN_BYTES);
    }

    /** 서로게이트 쌍을 가르지 않고 앞 n글자. */
    private static String headChars(String s, int n) {
        if (s.length() <= n) {
            return s;
        }
        int k = n;
        if (k > 0 && Character.isHighSurrogate(s.charAt(k - 1))) {
            k--;
        }
        return s.substring(0, k);
    }

    /** 읽는 상태. */
    private static final class Reader {
        final long from;
        final long until;
        final int budget;
        final long keepBytes;
        final List<String> kept = new ArrayList<>();
        int used;
        boolean stopped;
        int cutChars;
        long lineNo;
        final ByteArrayOutputStream current = new ByteArrayOutputStream();
        boolean currentHasBytes;

        Reader(long from, long until, int budget) {
            this.from = from;
            this.until = until;
            this.budget = budget;
            this.keepBytes = budget * 4L + 4;
        }

        boolean wanted() {
            long n = lineNo + 1;
            return n >= from && n < until && !stopped;
        }

        void take(byte[] buf, int start, int end) {
            currentHasBytes = currentHasBytes || end > start;
            if (!wanted() || current.size() >= keepBytes) {
                return;
            }
            int len = (int) Math.min(end - start, keepBytes - current.size());
            current.write(buf, start, len);
        }

        void endLine() {
            lineNo++;
            if (lineNo >= from && lineNo < until && !stopped) {
                String text = current.toString(StandardCharsets.UTF_8);
                if (text.endsWith("\r")) {
                    text = text.substring(0, text.length() - 1);
                }
                int needed = text.length() + (kept.isEmpty() ? 0 : 1);
                if (used + needed <= budget) {
                    kept.add(text);
                    used += needed;
                } else if (kept.isEmpty()) {
                    String head = headChars(text, budget);
                    kept.add(head);
                    cutChars = head.length();
                    stopped = true;
                } else {
                    stopped = true;
                }
            }
            current.reset();
            currentHasBytes = false;
        }
    }

    static Result read(Path file, int offset, Integer limit, int budget, long maxScanBytes) throws IOException {
        long from = offset;
        Reader r = new Reader(from, limit == null ? Long.MAX_VALUE : from + limit, budget);
        long scanned = 0;
        boolean exact = true;
        boolean endsWithNewline = false;
        try (InputStream in = Files.newInputStream(file)) {
            byte[] buf = new byte[CHUNK];
            while (true) {
                int n = in.read(buf);
                if (n < 0) {
                    break;
                }
                if (scanned + n > maxScanBytes) {
                    n = (int) (maxScanBytes - scanned);   // 한도까지만 세고 멈춘다
                    exact = false;
                }
                scanned += n;
                int start = 0;
                for (int i = 0; i < n; i++) {
                    if (buf[i] == '\n') {
                        r.take(buf, start, i);
                        r.endLine();
                        start = i + 1;
                    }
                }
                r.take(buf, start, n);
                if (n > 0) {
                    endsWithNewline = buf[n - 1] == '\n';
                }
                if (!exact) {
                    break;
                }
            }
        }
        if (exact && r.currentHasBytes) {
            r.endLine();
            endsWithNewline = false;
        }
        long total = r.lineNo;
        String totalText = exact ? "전체 " + total + "줄" : "전체 " + total + "줄 이상";
        if (from == 1 && r.cutChars == 0 && exact && r.kept.size() == total) {
            return new Result(String.join("\n", r.kept) + (endsWithNewline ? "\n" : ""), true);
        }
        if (r.kept.isEmpty()) {
            return new Result("[" + totalText + "이라 offset_line " + from + "에는 내용이 없습니다]", false);
        }
        String body = String.join("\n", r.kept);
        if (r.cutChars > 0) {
            String head = body + "\n[" + totalText + " 중 " + from + "번째 줄의 앞 " + r.cutChars + "자입니다(줄이 너무 깁니다";
            return new Result(from < total || !exact ? head + "). 다음 줄은 offset_line: " + (from + 1) + "]"
                    : head + ", 파일 끝)]", false);
        }
        long last = from + r.kept.size() - 1;
        String note = exact && last >= total
                ? "[" + totalText + " 중 " + from + "~" + last + "줄입니다(파일 끝)]"
                : "[" + totalText + " 중 " + from + "~" + last + "줄입니다. 이어서 읽으려면 offset_line: " + (last + 1) + "]";
        return new Result(body + "\n" + note, false);
    }
}
