package com.personalagent.skill.service;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.stream.IntStream;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.personalagent.TestProps;
import com.personalagent.skill.dto.Skill;
import com.personalagent.skill.dto.SkillSource;

/** S1: 스킬 머리말 해석, 서버 작업 공간 스킬, 합치기·OS, 목록 상한 (docs/design/memory-skills-design.md 5장). */
class SkillCatalogTest {

    @TempDir
    Path ws;

    static SkillSource src(String dir, String content) {
        return new SkillSource(dir, content);
    }

    @Test
    void 머리말_해석_이름_기본값_설명_필수_잘못된_이름_os() {
        Skill s = SkillCatalog.parse(src("deploy", "---\r\nname: thirst-deploy\r\ndescription: |\r\n  빌드하고\r\n  설치\r\n"
                + "os: [windows, darwin]\r\n---\r\n\r\n1. 빌드\r\n2. 설치\r\n"), SkillCatalog.PROJECT).orElseThrow();
        assertThat(s.name()).isEqualTo("thirst-deploy");
        assertThat(s.description()).isEqualTo("빌드하고 설치");
        assertThat(s.body()).isEqualTo("1. 빌드\n2. 설치");
        assertThat(s.os()).containsExactly("windows", "macos");
        assertThat(s.location()).isEqualTo(".agents/skills/deploy");
        assertThat(SkillCatalog.parse(src("backup", "---\ndescription: 백업\nos: linux\n---\nx"), SkillCatalog.SERVER)
                .orElseThrow()).satisfies(b -> {
                    assertThat(b.name()).isEqualTo("backup");
                    assertThat(b.os()).containsExactly("linux");
                });
        assertThat(SkillCatalog.parse(src("a", "---\nname: a\n---\n본문"), "서버")).isEmpty();            // 설명 없음
        assertThat(SkillCatalog.parse(src("a", "본문만"), "서버")).isEmpty();                              // 머리말 없음
        assertThat(SkillCatalog.parse(src("a", "---\nname: Bad Name\ndescription: d\n---\n"), "서버")).isEmpty();
        assertThat(SkillCatalog.parse(src("a", "---\n: [\ndescription: d\n---\n"), "서버")).isEmpty();      // YAML 아님
        assertThat(SkillCatalog.parse(src("한글", "---\ndescription: d\n---\n"), "서버")).isEmpty();        // 폴더 이름이 규칙 밖
    }

    @Test
    void 서버_작업_공간의_스킬을_읽고_SKILL_md가_없거나_큰_것은_건너뜀() throws Exception {
        Path base = ws.resolve(".agents/skills");
        Files.createDirectories(base.resolve("b-skill"));
        Files.writeString(base.resolve("b-skill/SKILL.md"), "---\ndescription: 비\n---\nB");
        Files.createDirectories(base.resolve("a-skill"));
        Files.writeString(base.resolve("a-skill/SKILL.md"), "---\ndescription: 에이\n---\nA");
        Files.createDirectories(base.resolve("empty"));
        Files.createDirectories(base.resolve("huge"));
        Files.writeString(base.resolve("huge/SKILL.md"), "---\ndescription: 큼\n---\n" + "x".repeat(40_000));
        SkillCatalog catalog = new SkillCatalog(TestProps.create(ws, 1024, Duration.ofSeconds(5), Map.of()));

        assertThat(catalog.serverSources()).extracting(SkillSource::dir).containsExactly("a-skill", "b-skill");
        assertThat(new SkillCatalog(TestProps.create(ws.resolve("none"), 1024, Duration.ofSeconds(5), Map.of()))
                .serverSources()).isEmpty();
    }

    @Test
    void 합치기는_프로젝트가_먼저이고_OS가_맞지_않으면_뺌() {
        Skill projectDeploy = new Skill("deploy", "프로젝트 배포", "P", SkillCatalog.PROJECT, ".agents/skills/deploy", List.of());
        Skill serverDeploy = new Skill("deploy", "서버 배포", "S", SkillCatalog.SERVER, ".agents/skills/deploy", List.of());
        Skill winOnly = new Skill("win", "윈도우", "W", SkillCatalog.SERVER, ".agents/skills/win", List.of("windows"));
        assertThat(SkillCatalog.merge(List.of(projectDeploy), List.of(serverDeploy, winOnly), "darwin"))
                .containsExactly(projectDeploy);
        assertThat(SkillCatalog.merge(List.of(), List.of(serverDeploy, winOnly), "win32"))
                .containsExactly(serverDeploy, winOnly);
        assertThat(SkillCatalog.merge(List.of(), List.of(winOnly), null)).containsExactly(winOnly);   // OS를 모르면 모두
    }

    @Test
    void 목록은_1500자_안에서_넘으면_설명을_줄이고_그래도_넘으면_이름만() {
        assertThat(SkillCatalog.index(List.of())).isEmpty();
        Skill one = new Skill("deploy", "빌드해 설치", "b", SkillCatalog.PROJECT, "l", List.of());
        assertThat(SkillCatalog.index(List.of(one)))
                .isEqualTo("## 스킬 (해당하는 작업이면 먼저 skill_view로 절차를 읽고 따릅니다)\n- deploy: 빌드해 설치 (프로젝트)\n");

        List<Skill> wordy = IntStream.range(0, 12).mapToObj(i -> new Skill("s" + i, "설명".repeat(60), "b",
                SkillCatalog.SERVER, "l", List.of())).toList();
        String shorter = SkillCatalog.index(wordy);
        assertThat(shorter).hasSizeLessThanOrEqualTo(1500).contains("- s0: " + "설명".repeat(25) + "… (서버)");

        List<Skill> many = IntStream.range(0, 50).mapToObj(i -> new Skill("skill-number-" + i, "설명".repeat(30), "b",
                SkillCatalog.SERVER, "l", List.of())).toList();
        String names = SkillCatalog.index(many);
        assertThat(names).hasSizeLessThanOrEqualTo(1500).contains("- 이름: skill-number-0, skill-number-1");
    }
}
