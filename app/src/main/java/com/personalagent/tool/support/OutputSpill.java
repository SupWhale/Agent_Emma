package com.personalagent.tool.support;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Duration;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.List;
import java.util.concurrent.ThreadLocalRandom;
import java.util.stream.Stream;

/**
 * 셸 출력 전체를 받아 두었다가 결과가 잘렸으면 작업 공간의 .pa/out/에 남긴다 (docs/design/tool-results-design.md 3장).
 * pa의 cli/src/tools/outputs.js와 같은 규칙: 64KB까지는 메모리에, 넘으면 파일에. 20MB까지 저장하고, 7일·50개만 남긴다.
 * 저장에 실패해도 명령은 실패로 보지 않는다(결과에 output_file이 없을 뿐).
 */
public final class OutputSpill {

    /** 저장 폴더 (작업 공간 기준). */
    public static final String OUT_DIR = ".pa/out";
    static final long MAX_SAVED_BYTES = 20L * 1024 * 1024;
    static final int KEEP_FILES = 50;
    static final Duration KEEP = Duration.ofDays(7);
    private static final int MEMORY_BYTES = 64 * 1024;
    private static final String CAPPED_NOTE = "[출력이 20MB를 넘어 이후는 저장하지 않았습니다]\n";
    private static final DateTimeFormatter STAMP = DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss");

    /** 저장한 파일 (작업 공간 기준 경로)과 줄 수. */
    public record Saved(String file, long lines) {}

    private final Path root;
    private final long maxBytes;
    private final int memoryBytes;
    private final List<byte[]> chunks = new ArrayList<>();
    private long saved;
    private boolean capped;
    private long newlines;
    private int lastByte = -1;
    private OutputStream stream;
    private Path file;
    private boolean failed;

    public OutputSpill(Path root) {
        this(root, MAX_SAVED_BYTES, MEMORY_BYTES);
    }

    OutputSpill(Path root, long maxBytes, int memoryBytes) {
        this.root = root;
        this.maxBytes = maxBytes;
        this.memoryBytes = memoryBytes;
    }

    public void write(byte[] b, int off, int len) {
        if (failed) {
            return;
        }
        int n = len;
        if (saved + n > maxBytes) {
            n = (int) Math.max(0, maxBytes - saved);
            capped = true;
        }
        if (n == 0) {
            return;
        }
        for (int i = off; i < off + n; i++) {
            if (b[i] == '\n') {
                newlines++;
            }
        }
        lastByte = b[off + n - 1];
        saved += n;
        if (stream == null) {
            byte[] copy = new byte[n];
            System.arraycopy(b, off, copy, 0, n);
            chunks.add(copy);
            if (saved > memoryBytes) {
                open();
            }
        } else {
            writeOut(b, off, n);
        }
    }

    private void open() {
        try {
            Path dir = root.resolve(OUT_DIR);
            Files.createDirectories(dir);
            Path ignore = root.resolve(".pa").resolve(".gitignore");
            if (!Files.exists(ignore)) {
                Files.writeString(ignore, "*\n");
            }
            String name = LocalDateTime.now().format(STAMP) + "-"
                    + HexFormat.of().formatHex(new byte[] {(byte) ThreadLocalRandom.current().nextInt(),
                            (byte) ThreadLocalRandom.current().nextInt()}) + ".log";
            file = dir.resolve(name);
            stream = Files.newOutputStream(file, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE);
            for (byte[] c : chunks) {
                stream.write(c);
            }
            chunks.clear();
        } catch (IOException | RuntimeException e) {
            fail();
        }
    }

    private void writeOut(byte[] b, int off, int len) {
        try {
            stream.write(b, off, len);
        } catch (IOException e) {
            fail();
        }
    }

    private void fail() {
        failed = true;
        discard();
    }

    /** 결과가 잘렸으면(keep) 파일로 남기고 그 경로·줄 수, 아니면 지우고 null. */
    public Saved finish(boolean keep) {
        if (!keep || failed || saved == 0) {
            discard();
            return null;
        }
        if (stream == null) {
            open();
        }
        if (failed) {
            return null;
        }
        long lines = newlines + (lastByte != '\n' ? 1 : 0);
        if (capped) {
            byte[] note = ((lastByte == '\n' ? "" : "\n") + CAPPED_NOTE).getBytes(StandardCharsets.UTF_8);
            writeOut(note, 0, note.length);
            lines++;
        }
        if (failed) {
            return null;
        }
        try {
            stream.close();
        } catch (IOException e) {
            // 닫기 실패는 무시 (내용은 이미 씀)
        }
        stream = null;
        prune();
        return new Saved(OUT_DIR + "/" + file.getFileName(), lines);
    }

    /** 저장하지 않는다 (잘리지 않음, 시간 초과·중단). */
    public void discard() {
        chunks.clear();
        if (stream != null) {
            try {
                stream.close();
            } catch (IOException e) {
                // 무시
            }
            stream = null;
        }
        if (file != null) {
            try {
                Files.deleteIfExists(file);
            } catch (IOException e) {
                // 무시
            }
            file = null;
        }
    }

    /** 7일 지난 파일을 지우고 최근 KEEP_FILES개만 남긴다. */
    private void prune() {
        Path dir = root.resolve(OUT_DIR);
        try (Stream<Path> listed = Files.list(dir)) {
            long now = System.currentTimeMillis();
            List<Path> logs = listed.filter(p -> p.getFileName().toString().endsWith(".log"))
                    .sorted(Comparator.comparingLong(OutputSpill::mtime).reversed()).toList();
            for (int i = 0; i < logs.size(); i++) {
                if (i >= KEEP_FILES || now - mtime(logs.get(i)) > KEEP.toMillis()) {
                    Files.deleteIfExists(logs.get(i));
                }
            }
        } catch (IOException | RuntimeException e) {
            // 정리 실패는 무시
        }
    }

    private static long mtime(Path p) {
        try {
            return Files.getLastModifiedTime(p).toMillis();
        } catch (IOException e) {
            return 0;
        }
    }
}
