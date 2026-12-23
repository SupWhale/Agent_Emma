package com.personalagent.tool.file.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.file.Files;
import java.nio.file.Path;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.personalagent.tool.exception.ToolFailureException;

/** 21.1 T1, T2. */
class WorkspacePathResolverTest {

    @TempDir
    Path tmp;

    @Test
    void T1_상위_경로와_절대_경로는_PATH_NOT_ALLOWED() throws Exception {
        Path ws = Files.createDirectories(tmp.resolve("ws"));
        WorkspacePathResolver resolver = new WorkspacePathResolver(ws);

        for (String bad : new String[] {"../secret.txt", "a/../../secret.txt", "..", "/etc/passwd"}) {
            assertThatThrownBy(() -> resolver.resolve(bad))
                    .as(bad)
                    .isInstanceOf(ToolFailureException.class)
                    .extracting(e -> ((ToolFailureException) e).code())
                    .isEqualTo("PATH_NOT_ALLOWED");
        }
    }

    @Test
    void 정상_경로와_루트() throws Exception {
        Path ws = Files.createDirectories(tmp.resolve("ws"));
        WorkspacePathResolver resolver = new WorkspacePathResolver(ws);

        assertThat(resolver.resolve("")).isEqualTo(ws.toAbsolutePath().normalize());
        assertThat(resolver.resolve(".")).isEqualTo(ws.toAbsolutePath().normalize());
        assertThat(resolver.resolve("a/b/../c.txt")).isEqualTo(ws.resolve("a/c.txt").toAbsolutePath().normalize());
        assertThat(resolver.resolve("new/dir/file.txt"))
                .isEqualTo(ws.resolve("new/dir/file.txt").toAbsolutePath().normalize());
    }

    @Test
    void T2_작업_공간_밖을_가리키는_심볼릭_링크는_PATH_NOT_ALLOWED() throws Exception {
        Path ws = Files.createDirectories(tmp.resolve("ws"));
        Path outside = Files.createDirectories(tmp.resolve("outside"));
        Files.writeString(outside.resolve("secret.txt"), "secret");
        Files.createSymbolicLink(ws.resolve("link"), outside);
        Files.createSymbolicLink(ws.resolve("dangling"), tmp.resolve("nowhere/file.txt"));
        Files.createDirectories(ws.resolve("inner"));
        Files.createSymbolicLink(ws.resolve("inside-link"), ws.resolve("inner"));
        WorkspacePathResolver resolver = new WorkspacePathResolver(ws);

        for (String bad : new String[] {"link", "link/secret.txt", "link/new.txt", "dangling"}) {
            assertThatThrownBy(() -> resolver.resolve(bad))
                    .as(bad)
                    .isInstanceOf(ToolFailureException.class)
                    .extracting(e -> ((ToolFailureException) e).code())
                    .isEqualTo("PATH_NOT_ALLOWED");
        }
        assertThat(resolver.resolve("inside-link/file.txt")).isNotNull();
    }
}
