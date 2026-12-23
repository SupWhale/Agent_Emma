package com.personalagent.tool.support;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import org.junit.jupiter.api.Test;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** S1: ssh_exec의 위험 판정이 pa와 같은 사례 파일(cli/test/fixtures/command-risk.json)의 결과와 같음. */
class CommandRiskTest {

    static final Path FIXTURE = Path.of("../cli/test/fixtures/command-risk.json");

    @Test
    void S1_사례_파일의_POSIX_판정과_같음() throws Exception {
        JsonNode cases = JsonMapper.builder().build().readTree(Files.readString(FIXTURE));
        assertThat(cases.size()).isGreaterThanOrEqualTo(50);
        for (JsonNode c : cases) {
            String command = c.get("command").asString();
            List<String> warnings = new ArrayList<>();
            c.get("warnings").forEach(w -> warnings.add(w.asString()));
            String blocked = c.get("blocked").isNull() ? null : c.get("blocked").asString();
            assertThat(CommandRisk.assess(command)).as(command).isEqualTo(new CommandRisk(blocked, warnings));
        }
    }

    @Test
    void 금지_메시지는_실행하지_않았음과_우회_금지를_담음() {
        assertThat(CommandRisk.blockedMessage(CommandRisk.BLOCK_DELETE)).isEqualTo(
                "절대 실행하지 않는 명령입니다: 루트·홈·시스템 폴더를 통째로 지우는 명령. 실행하지 않았습니다(변경 없음). "
                        + "같은 목적의 작업을 다른 명령이나 도구로 다시 시도하지 말고, 필요하면 사용자가 직접 실행해야 한다고 알리세요");
        assertThat(CommandRisk.assess(null)).isEqualTo(new CommandRisk(null, List.of()));
    }

    @Test
    void 보호_대상은_끝의_슬래시를_떼고_비교() {
        assertThat(List.of("/", "/*", "//", "/.", "~", "~/", "$HOME/", "${HOME}/*", "/usr", "/Users/me/", "/home/a"))
                .allMatch(CommandRisk::protectedTarget);
        assertThat(List.of("", ".", "*", "/tmp", "/usr/local/x", "/home/a/proj", "build/", "$BUILD/"))
                .noneMatch(CommandRisk::protectedTarget);
    }
}
