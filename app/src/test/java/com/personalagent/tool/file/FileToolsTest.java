package com.personalagent.tool.file;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.personalagent.TestProps;
import com.personalagent.config.AgentProperties;
import com.personalagent.tool.dto.ToolContext;
import com.personalagent.tool.dto.ToolPreview;
import com.personalagent.tool.exception.ToolFailureException;
import com.personalagent.tool.file.service.ReadTracker;
import com.personalagent.tool.file.service.WorkspacePathResolver;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** 21.1 T3, T4 및 파일 도구 기본 동작. */
class FileToolsTest {

    @TempDir
    Path ws;

    final JsonMapper json = JsonMapper.builder().build();
    AgentProperties props;
    WorkspacePathResolver resolver;
    ToolContext ctx;
    final ReadTracker reads = new ReadTracker();

    @BeforeEach
    void setUp() {
        props = TestProps.create(ws, 100, Duration.ofSeconds(5), Map.of());
        resolver = new WorkspacePathResolver(props);
        ctx = new ToolContext("s1", ws);
    }

    @Test
    void T3_old_str이_0회_또는_2회_일치하면_EDIT_MATCH_ERROR() throws Exception {
        Files.writeString(ws.resolve("a.txt"), "foo bar foo");
        FileEditTool tool = new FileEditTool(resolver, reads, json, props);

        assertCode(() -> tool.execute(args("{\"path\":\"a.txt\",\"old_str\":\"zzz\",\"new_str\":\"x\"}"), ctx),
                "EDIT_MATCH_ERROR");
        assertCode(() -> tool.execute(args("{\"path\":\"a.txt\",\"old_str\":\"foo\",\"new_str\":\"x\"}"), ctx),
                "EDIT_MATCH_ERROR");
        assertThat(Files.readString(ws.resolve("a.txt"))).isEqualTo("foo bar foo");
    }

    @Test
    void T3_old_str이_1회_일치하면_치환() throws Exception {
        Files.writeString(ws.resolve("a.txt"), "foo bar foo");
        FileEditTool tool = new FileEditTool(resolver, reads, json, props);

        String result = tool.execute(args("{\"path\":\"a.txt\",\"old_str\":\"bar\",\"new_str\":\"baz\"}"), ctx);

        assertThat(result).isEqualTo("{\"replaced\":1,\"line\":1}");
        assertThat(Files.readString(ws.resolve("a.txt"))).isEqualTo("foo baz foo");
    }

    @Test
    void T4_한도를_넘으면_앞부분과_이어_읽을_위치를_알려_주고_크기_오류는_없음() throws Exception {
        Files.writeString(ws.resolve("big.txt"), "123456789\n".repeat(2000));   // max-read-bytes(100)보다 큼
        FileReadTool tool = new FileReadTool(resolver, reads, props);

        String text = tool.execute(args("{\"path\":\"big.txt\"}"), ctx);
        assertThat(text).hasSizeLessThanOrEqualTo(8000)
                .endsWith("\n[전체 2000줄 중 1~780줄입니다. 이어서 읽으려면 offset_line: 781]");
        assertThat(reads.isCurrent("s1", ws.resolve("big.txt"))).isFalse();   // 일부만 읽음
    }

    @Test
    void T4_줄_범위_읽기() throws Exception {
        Files.writeString(ws.resolve("lines.txt"), "l1\nl2\nl3\nl4\nl5\n");
        FileReadTool tool = new FileReadTool(resolver, reads, props);

        assertThat(tool.execute(args("{\"path\":\"lines.txt\",\"offset_line\":2,\"limit_lines\":2}"), ctx))
                .isEqualTo("l2\nl3\n[전체 5줄 중 2~3줄입니다. 이어서 읽으려면 offset_line: 4]");
        assertThat(tool.execute(args("{\"path\":\"lines.txt\",\"offset_line\":4}"), ctx))
                .isEqualTo("l4\nl5\n[전체 5줄 중 4~5줄입니다(파일 끝)]");
        assertThat(tool.execute(args("{\"path\":\"lines.txt\",\"limit_lines\":1}"), ctx))
                .isEqualTo("l1\n[전체 5줄 중 1~1줄입니다. 이어서 읽으려면 offset_line: 2]");
        assertThat(tool.execute(args("{\"path\":\"lines.txt\",\"offset_line\":10}"), ctx))
                .isEqualTo("[전체 5줄이라 offset_line 10에는 내용이 없습니다]");
        assertThat(reads.isCurrent("s1", ws.resolve("lines.txt"))).isFalse();
        assertThat(tool.execute(args("{\"path\":\"lines.txt\"}"), ctx)).isEqualTo("l1\nl2\nl3\nl4\nl5\n");
        assertThat(reads.isCurrent("s1", ws.resolve("lines.txt"))).isTrue();
        assertCode(() -> tool.execute(args("{\"path\":\"lines.txt\",\"offset_line\":0}"), ctx), "INVALID_ARGUMENTS");
        assertCode(() -> tool.execute(args("{\"path\":\"none.txt\"}"), ctx), "FILE_NOT_FOUND");
    }

    @Test
    void file_write는_상위_디렉터리를_만들고_덮어씀() throws Exception {
        FileWriteTool tool = new FileWriteTool(resolver, reads, json, props);

        assertThat(tool.execute(args("{\"path\":\"d/e/f.txt\",\"content\":\"한글\"}"), ctx))
                .isEqualTo("{\"written_bytes\":6}");
        tool.execute(args("{\"path\":\"d/e/f.txt\",\"content\":\"new\"}"), ctx);
        assertThat(Files.readString(ws.resolve("d/e/f.txt"))).isEqualTo("new");
        assertCode(() -> tool.execute(args("{\"path\":\"../x.txt\",\"content\":\"x\"}"), ctx), "PATH_NOT_ALLOWED");
        assertCode(() -> tool.execute(args("{\"path\":\"a.txt\"}"), ctx), "INVALID_ARGUMENTS");
    }

    @Test
    void file_list는_1단계_항목을_나열() throws Exception {
        Files.createDirectories(ws.resolve("sub/deep"));
        Files.writeString(ws.resolve("b.txt"), "abc");
        FileListTool tool = new FileListTool(resolver, json, props);

        JsonNode list = json.readTree(tool.execute(args("{}"), ctx));
        assertThat(list).hasSize(2);
        assertThat(list.get(0).get("name").asString()).isEqualTo("b.txt");
        assertThat(list.get(0).get("type").asString()).isEqualTo("file");
        assertThat(list.get(0).get("size").asLong()).isEqualTo(3);
        assertThat(list.get(1).get("name").asString()).isEqualTo("sub");
        assertThat(list.get(1).get("type").asString()).isEqualTo("dir");
        assertCode(() -> tool.execute(args("{\"path\":\"missing\"}"), ctx), "FILE_NOT_FOUND");
    }

    @Test
    void file_write_append는_끝에_이어_쓰고_없으면_새로_만듦() throws Exception {
        FileWriteTool tool = new FileWriteTool(resolver, reads, json, props);

        assertThat(tool.execute(args("{\"path\":\"big.txt\",\"content\":\"part1\\n\",\"append\":true}"), ctx))
                .isEqualTo("{\"written_bytes\":6,\"appended\":true}");
        tool.execute(args("{\"path\":\"big.txt\",\"content\":\"part2\\n\",\"append\":true}"), ctx);
        assertThat(Files.readString(ws.resolve("big.txt"))).isEqualTo("part1\npart2\n");
        assertCode(() -> tool.execute(args("{\"path\":\"big.txt\",\"content\":\"x\",\"append\":\"yes\"}"), ctx),
                "INVALID_ARGUMENTS");
    }

    @Test
    void 미리보기_file_edit는_diff와_경고_일치하지_않으면_실행_전에_EDIT_MATCH_ERROR() throws Exception {
        Files.writeString(ws.resolve("a.py"), "x = 1\ny = 2\n");
        FileEditTool tool = new FileEditTool(resolver, reads, json, props);

        ToolPreview p = tool.preview(args("{\"path\":\"a.py\",\"old_str\":\"y = 2\",\"new_str\":\"y = 3\"}"), ctx)
                .orElseThrow();
        assertThat(p.diff()).isEqualTo("--- a/a.py\n+++ b/a.py\n@@ -1,2 +1,2 @@\n x = 1\n-y = 2\n+y = 3\n");
        assertThat(p.warnings()).isEmpty();
        assertCode(() -> tool.preview(args("{\"path\":\"a.py\",\"old_str\":\"zzz\",\"new_str\":\"x\"}"), ctx),
                "EDIT_MATCH_ERROR");
        assertThat(Files.readString(ws.resolve("a.py"))).isEqualTo("x = 1\ny = 2\n");
    }

    @Test
    void 미리보기_file_write는_새_파일_전체_이어_쓰기는_추가된_줄() throws Exception {
        FileWriteTool tool = new FileWriteTool(resolver, reads, json, props);
        assertThat(tool.preview(args("{\"path\":\"n.txt\",\"content\":\"a\\n\"}"), ctx).orElseThrow().diff())
                .isEqualTo("--- /dev/null\n+++ b/n.txt\n@@ -0,0 +1,1 @@\n+a\n");
        Files.writeString(ws.resolve("o.txt"), "one\n");
        ToolPreview appended = tool.preview(args("{\"path\":\"o.txt\",\"content\":\"two\\n\",\"append\":true}"), ctx)
                .orElseThrow();
        assertThat(appended.diff()).isEqualTo("--- a/o.txt\n+++ b/o.txt\n@@ -1,1 +1,2 @@\n one\n+two\n");
        // 읽지 않은 기존 파일 덮어쓰기는 승인 전에 NOT_READ
        assertCode(() -> tool.preview(args("{\"path\":\"o.txt\",\"content\":\"two\\n\"}"), ctx), "NOT_READ");
        new FileReadTool(resolver, reads, props).execute(args("{\"path\":\"o.txt\"}"), ctx);
        ToolPreview over = tool.preview(args("{\"path\":\"o.txt\",\"content\":\"two\\n\"}"), ctx).orElseThrow();
        assertThat(over.warnings()).singleElement().asString().contains("통째로 덮어씁니다");
    }

    private JsonNode args(String s) {
        return json.readTree(s);
    }

    private static void assertCode(org.assertj.core.api.ThrowableAssert.ThrowingCallable call, String code) {
        assertThatThrownBy(call).isInstanceOf(ToolFailureException.class)
                .extracting(e -> ((ToolFailureException) e).code())
                .isEqualTo(code);
    }

    @Test
    void S2_읽기_확인_다른_세션_읽은_뒤_바뀜_엠마가_쓴_뒤() throws Exception {
        Files.writeString(ws.resolve("a.txt"), "one\n");
        FileReadTool read = new FileReadTool(resolver, reads, props);
        FileWriteTool write = new FileWriteTool(resolver, reads, json, props);
        ToolContext other = new ToolContext("s2", ws);

        assertCode(() -> write.execute(args("{\"path\":\"a.txt\",\"content\":\"x\"}"), ctx), "NOT_READ");
        read.execute(args("{\"path\":\"a.txt\"}"), other);
        assertCode(() -> write.execute(args("{\"path\":\"a.txt\",\"content\":\"x\"}"), ctx), "NOT_READ");   // 다른 세션
        read.execute(args("{\"path\":\"a.txt\"}"), ctx);
        assertThat(write.execute(args("{\"path\":\"a.txt\",\"content\":\"two\\n\"}"), ctx)).isEqualTo("{\"written_bytes\":4}");
        assertThat(write.execute(args("{\"path\":\"a.txt\",\"content\":\"three\\n\"}"), ctx)).contains("written_bytes");
        Files.writeString(ws.resolve("a.txt"), "changed by someone else\n");
        Files.setLastModifiedTime(ws.resolve("a.txt"), java.nio.file.attribute.FileTime.fromMillis(1_000));
        assertCode(() -> write.execute(args("{\"path\":\"a.txt\",\"content\":\"x\"}"), ctx), "NOT_READ");
        assertThat(write.execute(args("{\"path\":\"a.txt\",\"content\":\"more\\n\",\"append\":true}"), ctx))
                .contains("\"appended\":true");
    }

    @Test
    void S2_공백을_무시하고_맞추면_matched와_diff_CRLF는_유지() throws Exception {
        Files.writeString(ws.resolve("a.py"), "if x:\r\n\ty = 1\r\n\tz = 2\r\n");
        FileEditTool tool = new FileEditTool(resolver, reads, json, props);
        String argsJson = "{\"path\":\"a.py\",\"old_str\":\"    y = 1\",\"new_str\":\"    y = 10\"}";

        ToolPreview p = tool.preview(args(argsJson), ctx).orElseThrow();
        assertThat(p.warnings().get(0))
                .isEqualTo("old_str과 정확히 같은 곳이 없어 공백·들여쓰기 차이를 무시하고 2번째 줄에 맞췄습니다. diff를 확인하세요");
        JsonNode result = json.readTree(tool.execute(args(argsJson), ctx));
        assertThat(result.get("line").asInt()).isEqualTo(2);
        assertThat(result.get("matched").asString()).isEqualTo("whitespace");
        assertThat(result.get("diff").asString()).contains("-\ty = 1\n+\ty = 10");
        assertThat(Files.readString(ws.resolve("a.py"))).isEqualTo("if x:\r\n\ty = 10\r\n\tz = 2\r\n");
        assertThat(reads.isCurrent("s1", ws.resolve("a.py"))).isTrue();   // 엠마가 고친 파일
    }

    @Test
    void 끼워_넣기는_기존_줄을_두고_결과는_inserted와_line_CRLF_유지_미리보기와_인자_규칙() throws Exception {
        Files.writeString(ws.resolve("main.js"), "function createWindow() {\r\n  win.loadFile(INDEX);\r\n}\r\n");
        FileEditTool tool = new FileEditTool(resolver, reads, json, props);
        String insert = "{\"path\":\"main.js\",\"insert_after\":\"win.loadFile(INDEX);\","
                + "\"new_str\":\"  if (SMOKE) {\\n    log('SMOKE_OK');\\n  }\"}";

        ToolPreview p = tool.preview(args(insert), ctx).orElseThrow();
        assertThat(p.diff()).contains("   win.loadFile(INDEX);\n+  if (SMOKE) {\n+    log('SMOKE_OK');\n+  }\n }\n");
        assertThat(p.warnings()).isEmpty();
        assertThat(json.readTree(tool.execute(args(insert), ctx)))
                .isEqualTo(json.readTree("{\"inserted\":3,\"line\":3}"));
        assertThat(Files.readString(ws.resolve("main.js"))).isEqualTo(
                "function createWindow() {\r\n  win.loadFile(INDEX);\r\n  if (SMOKE) {\r\n    log('SMOKE_OK');\r\n  }\r\n}\r\n");

        assertThat(json.readTree(tool.execute(args("{\"path\":\"main.js\",\"insert_before\":\"function createWindow\","
                + "\"new_str\":\"// 창\",\"old_str\":\"\",\"insert_after\":\"\"}"), ctx)))
                .isEqualTo(json.readTree("{\"inserted\":1,\"line\":1}"));   // 빈 문자열 인자는 주지 않은 것
        assertThatThrownBy(() -> tool.preview(args("{\"path\":\"main.js\",\"insert_after\":\"}\",\"insert_before\":\"{\","
                + "\"new_str\":\"x\"}"), ctx)).hasMessage("insert_after와 insert_before는 함께 쓸 수 없습니다. 하나만 주세요");
        assertThatThrownBy(() -> tool.preview(args("{\"path\":\"main.js\",\"insert_after\":\"}\",\"old_str\":\"}\","
                + "\"new_str\":\"x\"}"), ctx)).hasMessageStartingWith("old_str과 insert_after·insert_before는 함께 쓸 수 없습니다");
        assertCode(() -> tool.preview(args("{\"path\":\"main.js\",\"new_str\":\"x\"}"), ctx), "INVALID_ARGUMENTS");
    }

    @Test
    void file_edit_정의는_서버와_pa가_같은_항목과_설명() {
        String server = new FileEditTool(resolver, reads, json, props).inputSchema();
        String client = new com.personalagent.tool.client.service.ClientToolCatalog(props).find("file_edit").orElseThrow()
                .inputSchema();
        for (String schema : List.of(server, client)) {
            JsonNode node = json.readTree(schema);
            assertThat(node.get("properties").propertyNames())
                    .containsExactly("path", "old_str", "new_str", "insert_after", "insert_before");
            assertThat(node.get("required").toString()).isEqualTo("[\"path\",\"new_str\"]");
        }
        assertThat(new com.personalagent.tool.client.service.ClientToolCatalog(props).find("file_edit").orElseThrow()
                .description()).startsWith(FileEditTool.DESCRIPTION).contains("insert_after");
    }

    @Test
    void S2_JSON은_쓰기_전_경고와_결과의_syntax_error_주석이_있으면_허용() throws Exception {
        FileWriteTool write = new FileWriteTool(resolver, reads, json, props);
        assertThat(write.preview(args("{\"path\":\"c.json\",\"content\":\"{\\\"a\\\": 1,,}\"}"), ctx).orElseThrow()
                .warnings()).anySatisfy(w -> assertThat(w).startsWith("쓰면 JSON 구문 오류: "));
        assertThat(json.readTree(write.execute(args("{\"path\":\"c.json\",\"content\":\"{\\\"a\\\": 1,}\"}"), ctx))
                .get("syntax_error").asString()).startsWith("JSON 구문 오류: ");
        assertThat(write.execute(args("{\"path\":\"cfg.json\",\"content\":\"{\\n // c\\n \\\"a\\\": 1,\\n}\"}"), ctx))
                .doesNotContain("syntax_error");
        assertThat(write.execute(args("{\"path\":\"tsconfig.json\",\"content\":\"{\\\"a\\\": [1,],}\"}"), ctx))
                .doesNotContain("syntax_error");
        assertThat(write.execute(args("{\"path\":\"n.txt\",\"content\":\"{\"}"), ctx)).doesNotContain("syntax_error");

        Files.writeString(ws.resolve("d.json"), "{\"a\": 1}\n");
        FileEditTool edit = new FileEditTool(resolver, reads, json, props);
        assertThat(json.readTree(edit.execute(args("{\"path\":\"d.json\",\"old_str\":\"1}\",\"new_str\":\"1,,}\"}"), ctx))
                .get("syntax_error").asString()).startsWith("JSON 구문 오류: ");
    }
}
