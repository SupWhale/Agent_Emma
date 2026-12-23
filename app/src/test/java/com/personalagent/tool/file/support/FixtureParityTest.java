package com.personalagent.tool.file.support;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.personalagent.tool.exception.ToolFailureException;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** S1: 공백 허용 맞추기·이어 읽기가 pa와 같은 사례 파일(cli/test/fixtures/)의 결과와 같음. */
class FixtureParityTest {

    static final JsonMapper JSON = JsonMapper.builder().build();

    @TempDir
    Path dir;

    static JsonNode fixture(String name) throws Exception {
        return JSON.readTree(Files.readString(Path.of("../cli/test/fixtures/" + name)));
    }

    @Test
    void S1_공백_허용_맞추기() throws Exception {
        JsonNode cases = fixture("edit-match.json");
        assertThat(cases.size()).isGreaterThanOrEqualTo(14);
        for (JsonNode c : cases) {
            String name = c.get("name").asString();
            String text = c.get("text").asString();
            String oldStr = c.get("old_str").asString();
            String newStr = c.get("new_str").asString();
            if (c.has("error")) {
                assertThatThrownBy(() -> EditMatch.find(text, oldStr, newStr)).as(name)
                        .isInstanceOf(ToolFailureException.class)
                        .hasMessage(c.get("message").asString())
                        .extracting(e -> ((ToolFailureException) e).code()).isEqualTo(c.get("error").asString());
            } else {
                EditMatch m = EditMatch.find(text, oldStr, newStr);
                assertThat(m.updated()).as(name).isEqualTo(c.get("updated").asString());
                assertThat(m.line()).as(name).isEqualTo(c.get("line").asInt());
                assertThat(m.mode()).as(name).isEqualTo(c.get("mode").asString());
            }
        }
    }

    @Test
    void S1_끼워_넣기() throws Exception {
        JsonNode cases = fixture("edit-insert.json");
        assertThat(cases.size()).isGreaterThanOrEqualTo(15);
        for (JsonNode c : cases) {
            String name = c.get("name").asString();
            String text = c.get("text").asString();
            boolean after = c.has("insert_after");
            String anchor = c.get(after ? "insert_after" : "insert_before").asString();
            String newStr = c.get("new_str").asString();
            if (c.has("error")) {
                assertThatThrownBy(() -> EditMatch.insert(text, anchor, newStr, after)).as(name)
                        .isInstanceOf(ToolFailureException.class)
                        .hasMessage(c.get("message").asString())
                        .extracting(e -> ((ToolFailureException) e).code()).isEqualTo(c.get("error").asString());
            } else {
                EditMatch m = EditMatch.insert(text, anchor, newStr, after);
                assertThat(m.updated()).as(name).isEqualTo(c.get("updated").asString());
                assertThat(m.line()).as(name).isEqualTo(c.get("line").asInt());
                assertThat(m.mode()).as(name).isEqualTo(c.get("mode").asString());
                assertThat(m.warning()).as(name).isEqualTo(c.has("warning") ? c.get("warning").asString() : null);
            }
        }
    }

    @Test
    void S1_이어_읽기() throws Exception {
        for (JsonNode c : fixture("file-read.json")) {
            Path file = dir.resolve("f.txt");
            Files.writeString(file, c.get("content").asString(), StandardCharsets.UTF_8);
            FileWindow.Result r = FileWindow.read(file, c.has("offset") ? c.get("offset").asInt() : 1,
                    c.has("limit") ? c.get("limit").asInt() : null, c.get("budget").asInt());
            assertThat(r).as(c.get("name").asString())
                    .isEqualTo(new FileWindow.Result(c.get("text").asString(), c.get("full").asBoolean()));
        }
    }

    @Test
    void 줄_수_세기_한도를_넘으면_이상() throws Exception {
        Path file = dir.resolve("f.txt");
        Files.writeString(file, "a\nb\nc\nd\n");
        assertThat(FileWindow.read(file, 1, 1, 100, 4).text())
                .isEqualTo("a\n[전체 2줄 이상 중 1~1줄입니다. 이어서 읽으려면 offset_line: 2]");
    }
}
