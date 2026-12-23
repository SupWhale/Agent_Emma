package com.personalagent.tool.dto;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.charset.StandardCharsets;

import org.junit.jupiter.api.Test;

import tools.jackson.databind.json.JsonMapper;

import com.personalagent.tool.support.OutputBuffer;
import com.personalagent.tool.support.TextLimit;

/** 셸 결과 해석, 출력 자르기(앞·뒤 남기기), 결과 JSON 맞추기. */
class ShellResultTest {

    @Test
    void 셸_결과를_읽고_도구_오류나_다른_형식은_없음() {
        ShellResult r = ShellResult.parse("{\"exit_code\":1,\"stdout\":\"a\\nb\",\"stderr\":\"e\"}").orElseThrow();
        assertThat(r).isEqualTo(new ShellResult(1, "a\nb", "e"));
        assertThat(r.failed()).isTrue();
        assertThat(r.outputChars()).isEqualTo(4);

        assertThat(ShellResult.parse("{\"error\":\"TIMEOUT\",\"message\":\"x\"}")).isEmpty();
        assertThat(ShellResult.parse("{\"written_bytes\":1}")).isEmpty();
        assertThat(ShellResult.parse(null)).isEmpty();
    }

    @Test
    void 이전_pa가_잘라_깨진_JSON이면_종료_코드만() {
        ShellResult r = ShellResult.parse("{\"exit_code\":0,\"stdout\":\"aaa\n...[truncated 5 chars]").orElseThrow();
        assertThat(r).isEqualTo(new ShellResult(0, null, null));
    }

    @Test
    void 끝_줄_n개() {
        assertThat(ShellResult.lastLines("a\nb\nc\n", 2, 100)).isEqualTo("b\nc");
        assertThat(ShellResult.lastLines("a\r\nb\r\n", 5, 100)).isEqualTo("a\nb");
        assertThat(ShellResult.lastLines("\nabc", 2, 100)).isEqualTo("\nabc");
        assertThat(ShellResult.lastLines("abcdef", 1, 3)).isEqualTo("def");
        assertThat(ShellResult.lastLines("abc", 0, 100)).isEmpty();
        assertThat(ShellResult.lastLines(null, 3, 100)).isNull();
    }

    @Test
    void 앞_1_3과_뒤_2_3를_남김() {
        assertThat(TextLimit.headTail("abc", 3)).isEqualTo("abc");
        assertThat(TextLimit.headTail("0123456789", 6)).isEqualTo("01\n...[truncated 4 chars]\n6789");
    }

    @Test
    void 버퍼는_가운데를_버려도_끝_줄이_남고_버린_글자를_셈() {
        OutputBuffer buf = new OutputBuffer(30);
        for (int i = 0; i < 100; i++) {
            write(buf, "line %03d\n".formatted(i));
        }
        write(buf, "DEPLOY_DONE ok\n");

        assertThat(buf.length()).isEqualTo(100 * 9 + 15);
        String text = buf.text(30);
        assertThat(text).startsWith("line 000\nl").endsWith("DEPLOY_DONE ok\n")
                .contains("[truncated " + (buf.length() - 30) + " chars]");
    }

    @Test
    void 버퍼는_한글도_글자_단위로_자름() {
        OutputBuffer buf = new OutputBuffer(9);
        write(buf, "가나다라마바사아자차카타파하".repeat(3));

        assertThat(buf.text(9)).startsWith("가나다\n...[truncated").endsWith("자차카타파하").doesNotContain("\uFFFD");
    }

    @Test
    void 결과_JSON은_이스케이프로_길어져도_한도_안에_들고_짧은_stderr의_자리는_stdout이_씀() {
        OutputBuffer out = new OutputBuffer(400);
        write(out, "C:\\a\\b\n".repeat(200) + "BUILD FAILED: error at end\n");
        OutputBuffer err = new OutputBuffer(400);
        write(err, "warn\n");
        JsonMapper json = JsonMapper.builder().build();

        String result = TextLimit.fit((o, e) -> json.createObjectNode().put("exit_code", 1)
                .put("stdout", out.text(o)).put("stderr", err.text(e)).toString(), out.length(), err.length(), 400);

        assertThat(result.length()).isLessThanOrEqualTo(400);
        ShellResult r = ShellResult.parse(result).orElseThrow();
        assertThat(r.stderr()).isEqualTo("warn\n");
        assertThat(r.stdout()).endsWith("BUILD FAILED: error at end\n").contains("[truncated");
    }

    private static void write(OutputBuffer buf, String s) {
        byte[] b = s.getBytes(StandardCharsets.UTF_8);
        buf.write(b, 0, b.length);
    }
}
