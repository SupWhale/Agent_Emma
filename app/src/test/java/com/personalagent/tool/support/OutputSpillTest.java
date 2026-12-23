package com.personalagent.tool.support;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.util.List;
import java.util.stream.Stream;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** 잘린 셸 출력 저장: 메모리→파일, 저장 한도, 보관 (pa의 outputs.js와 같은 규칙). */
class OutputSpillTest {

    @TempDir
    Path root;

    @Test
    void 한도를_넘으면_끝에_표시하고_7일_지난_것과_최근_50개_밖은_지움() throws Exception {
        Path dir = root.resolve(OutputSpill.OUT_DIR);
        Files.createDirectories(dir);
        long now = System.currentTimeMillis();
        for (int i = 0; i < 55; i++) {
            Path p = dir.resolve("old-%02d.log".formatted(i));
            Files.writeString(p, "x");
            Files.setLastModifiedTime(p, FileTime.fromMillis(i < 5 ? now - 8L * 24 * 3600 * 1000 : now - i * 1000L));
        }
        Files.writeString(dir.resolve("keep.txt"), "not a log");

        OutputSpill spill = new OutputSpill(root, 10, 4);
        byte[] data = "0123456789abcdef\n".getBytes(StandardCharsets.UTF_8);
        spill.write(data, 0, data.length);
        OutputSpill.Saved saved = spill.finish(true);

        assertThat(Files.readString(root.resolve(saved.file())))
                .isEqualTo("0123456789\n[출력이 20MB를 넘어 이후는 저장하지 않았습니다]\n");
        assertThat(saved.lines()).isEqualTo(2);
        List<String> logs;
        try (Stream<Path> s = Files.list(dir)) {
            logs = s.map(p -> p.getFileName().toString()).filter(n -> n.endsWith(".log")).toList();
        }
        assertThat(logs).hasSize(OutputSpill.KEEP_FILES).contains(Path.of(saved.file()).getFileName().toString())
                .doesNotContain("old-00.log", "old-04.log", "old-54.log");
        assertThat(dir.resolve("keep.txt")).exists();
    }

    @Test
    void 잘리지_않았으면_파일을_남기지_않음() throws Exception {
        OutputSpill spill = new OutputSpill(root, 1000, 4);
        byte[] data = "0123456789\n".getBytes(StandardCharsets.UTF_8);
        spill.write(data, 0, data.length);   // 메모리 한도(4)를 넘어 파일을 열었음
        assertThat(spill.finish(false)).isNull();
        try (Stream<Path> s = Files.list(root.resolve(OutputSpill.OUT_DIR))) {
            assertThat(s.count()).isZero();
        }
    }
}
