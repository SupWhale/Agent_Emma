package com.personalagent.tool.support;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;

/**
 * 명령 출력을 앞부분과 끝부분만 보관하는 버퍼. 메모리를 제한하려고 바이트 단위로 보관하고(글자당 최대 4바이트),
 * 가운데에서 버린 바이트는 UTF-8 글자 수로 센다. 보여 줄 때는 {@link TextLimit#headTail}과 같은 비율로 자른다.
 */
public final class OutputBuffer {

    private final int headBytes;
    private final ByteArrayOutputStream head = new ByteArrayOutputStream();
    private final byte[] tail;
    private long tailWritten;
    private long droppedChars;

    /** @param capacityChars 보여 줄 수 있는 최대 글자 수 */
    public OutputBuffer(int capacityChars) {
        int headChars = Math.max(1, capacityChars / 3);
        this.headBytes = headChars * 4;
        this.tail = new byte[Math.max(1, capacityChars - headChars) * 4];
    }

    public void write(byte[] b, int off, int len) {
        int toHead = Math.max(0, Math.min(len, headBytes - head.size()));
        head.write(b, off, toHead);
        for (int i = off + toHead; i < off + len; i++) {
            int pos = (int) (tailWritten % tail.length);
            if (tailWritten >= tail.length && (tail[pos] & 0xC0) != 0x80) {
                droppedChars++;   // 덮어써 버리는 바이트 중 글자의 첫 바이트
            }
            tail[pos] = b[i];
            tailWritten++;
        }
    }

    /** 가운데를 이미 버렸는지. */
    public boolean dropped() {
        return tailWritten > tail.length;
    }

    /** 자르지 않았을 때의 글자 수 (가운데에서 버린 글자 포함). */
    public long length() {
        if (tailWritten <= tail.length) {
            return contiguous().length();
        }
        return head().length() + tailText().length() + droppedChars;
    }

    /** 최대 limitChars(잘림 표시 제외)로 앞 1/3과 뒤 2/3를 남긴 출력. */
    public String text(int limitChars) {
        if (tailWritten <= tail.length) {
            return TextLimit.headTail(contiguous(), limitChars);
        }
        String h = head();
        String t = tailText();
        int headChars = limitChars / 3;
        int tailChars = limitChars - headChars;
        String hh = h.length() > headChars ? h.substring(0, headChars) : h;
        String tt = t.length() > tailChars ? t.substring(t.length() - tailChars) : t;
        long omitted = (h.length() - hh.length()) + droppedChars + (t.length() - tt.length());
        return hh + TextLimit.marker(omitted) + tt;
    }

    /** 버린 바이트가 없을 때: 앞부분과 끝부분을 이어 한 번에 해석한다(경계에서 글자가 갈리지 않게). */
    private String contiguous() {
        ByteArrayOutputStream all = new ByteArrayOutputStream(head.size() + (int) tailWritten);
        all.writeBytes(head.toByteArray());
        all.write(tail, 0, (int) tailWritten);
        return all.toString(StandardCharsets.UTF_8);
    }

    private String head() {
        return head.toString(StandardCharsets.UTF_8);
    }

    /** 가운데를 버린 뒤의 끝부분 (첫 글자가 잘렸으면 그 바이트는 뺌). */
    private String tailText() {
        int start = (int) (tailWritten % tail.length);
        byte[] ordered = new byte[tail.length];
        System.arraycopy(tail, start, ordered, 0, tail.length - start);
        System.arraycopy(tail, 0, ordered, tail.length - start, start);
        // 첫 글자가 잘렸으면 이어지는 바이트를 건너뛴다
        int skip = 0;
        while (skip < ordered.length && (ordered[skip] & 0xC0) == 0x80) {
            skip++;
        }
        return new String(ordered, skip, ordered.length - skip, StandardCharsets.UTF_8);
    }
}
