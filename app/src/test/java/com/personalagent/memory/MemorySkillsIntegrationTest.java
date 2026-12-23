package com.personalagent.memory;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.List;
import java.util.stream.Stream;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.web.server.LocalServerPort;

import com.personalagent.IntegrationTestSupport;
import com.personalagent.config.AgentProperties;
import com.personalagent.memory.repository.MemoryEntryRepository;
import com.personalagent.memory.service.MemoryService.Target;
import com.personalagent.memory.service.MemoryService;
import com.personalagent.model.dto.AgentMessage;
import com.personalagent.model.dto.ModelReply;
import com.personalagent.model.dto.Role;
import com.personalagent.model.dto.ToolCallRequest;
import com.personalagent.model.dto.ToolDefinition;
import com.personalagent.ws.TestWsClient;

import tools.jackson.databind.json.JsonMapper;

/** C1·M2·S1·S2: 세션 시작 스냅샷, 승인을 거친 기억 저장, 서버·프로젝트 스킬과 skill_view (docs/design/memory-skills-design.md). */
class MemorySkillsIntegrationTest extends IntegrationTestSupport {

    static final JsonMapper JSON = JsonMapper.builder().build();

    @LocalServerPort
    int port;
    @Autowired
    MemoryService memory;
    @Autowired
    MemoryEntryRepository repository;
    @Autowired
    AgentProperties props;

    Path skills;

    @BeforeEach
    void setUp() throws Exception {
        repository.deleteAll();
        skills = Path.of(props.tools().workspaceRoot()).resolve(".agents/skills");
        deleteSkills();
    }

    @AfterEach
    void tearDown() throws Exception {
        repository.deleteAll();
        deleteSkills();
    }

    void deleteSkills() throws Exception {
        if (Files.exists(skills)) {
            try (Stream<Path> s = Files.walk(skills)) {
                for (Path p : s.sorted(Comparator.reverseOrder()).toList()) {
                    Files.delete(p);
                }
            }
        }
    }

    void serverSkill(String dir, String content) throws Exception {
        Files.createDirectories(skills.resolve(dir));
        Files.writeString(skills.resolve(dir).resolve("SKILL.md"), content);
    }

    static void send(TestWsClient c, String text) throws Exception {
        c.send(JSON.writeValueAsString(java.util.Map.of("type", "chat.send", "text", text)));
    }

    TestWsClient web() throws Exception {
        TestWsClient c = TestWsClient.connect(port, "test-token");
        c.send("{\"type\":\"session.start\"}");
        c.await("session.started");
        return c;
    }

    @Test
    void C1_같은_세션은_중간에_기억이_바뀌어도_시스템_프롬프트가_같고_새_세션은_바뀐_기억을_담음() throws Exception {
        memory.apply("owner", "add", Target.MEMORY, "빌드는 deploy.ps1", null);
        fakeModel.reply(ModelReply.text("1")).reply(ModelReply.text("2")).reply(ModelReply.text("3"));
        try (TestWsClient first = web()) {
            send(first, "하나");
            first.await("chat.reply");
            memory.apply("owner", "add", Target.USER, "호칭은 선생님", null);
            send(first, "둘");
            first.await("chat.reply");
        }
        try (TestWsClient second = web()) {
            send(second, "셋");
            second.await("chat.reply");
        }
        var inv = fakeModel.invocations();
        assertThat(inv.get(0).systemPrompt()).contains("## 기억").contains("- 빌드는 deploy.ps1")
                .doesNotContain("호칭은 선생님");
        assertThat(inv.get(1).systemPrompt()).isEqualTo(inv.get(0).systemPrompt());
        assertThat(inv.get(2).systemPrompt()).contains("사용자 (7/1000자)\n- 호칭은 선생님");
    }

    @Test
    void M2_memory는_승인을_거쳐_저장되고_결과로_지금_목록을_돌려줌() throws Exception {
        fakeModel.reply(ModelReply.toolCalls(new ToolCallRequest("c1", "memory",
                        "{\"action\":\"add\",\"target\":\"user\",\"content\":\"답은 짧게\"}")))
                .reply(ModelReply.text("기억했습니다"));
        try (TestWsClient c = web()) {
            send(c, "앞으로 답은 짧게 해");
            var req = c.await("tool.approval_request");
            assertThat(req.get("tool_name").asString()).isEqualTo("memory");
            c.send("{\"type\":\"approval.response\",\"approval_id\":\"" + req.get("approval_id").asString()
                    + "\",\"approved\":true}");
            c.await("chat.reply");
        }
        assertThat(memory.entries("owner", Target.USER)).containsExactly("답은 짧게");
        String result = fakeModel.invocations().get(1).history().stream().filter(m -> m.role() == Role.TOOL)
                .map(AgentMessage::result).findFirst().orElseThrow();
        assertThat(JSON.readTree(result).get("entries").get("user").get(0).asString()).isEqualTo("답은 짧게");
    }

    @Test
    void S1_S2_서버_스킬은_목록에_들고_skill_view로_본문을_읽으며_OS가_맞지_않으면_빠지고_스킬이_없으면_도구도_없음()
            throws Exception {
        try (TestWsClient none = web()) {
            fakeModel.reply(ModelReply.text("없음"));
            send(none, "안녕");
            none.await("chat.reply");
        }
        assertThat(fakeModel.invocations().get(0).tools()).extracting(ToolDefinition::name)
                .contains("memory", "chat_search", "chat_read").doesNotContain("skill_view");
        assertThat(fakeModel.invocations().get(0).systemPrompt()).doesNotContain("## 스킬");

        serverSkill("server-backup", "---\ndescription: 홈 서버 백업 확인\n---\n1. ssh_exec로 백업 폴더 확인\n");
        serverSkill("win-only", "---\ndescription: 윈도우 전용\nos: windows\n---\nW\n");
        fakeModel.reply(ModelReply.toolCalls(new ToolCallRequest("c1", "skill_view", "{\"name\":\"server-backup\"}"),
                        new ToolCallRequest("c2", "skill_view", "{\"name\":\"win-only\"}")))
                .reply(ModelReply.text("확인"));
        try (TestWsClient c = web()) {
            send(c, "백업 확인해");
            c.await("chat.reply");
        }
        var inv = fakeModel.invocations().get(1);
        assertThat(inv.systemPrompt()).contains("## 스킬 (해당하는 작업이면 먼저 skill_view로 절차를 읽고 따릅니다)\n"
                + "- server-backup: 홈 서버 백업 확인 (서버)").doesNotContain("win-only");
        assertThat(inv.tools()).extracting(ToolDefinition::name).contains("skill_view");
        List<String> results = fakeModel.invocations().get(2).history().stream().filter(m -> m.role() == Role.TOOL)
                .map(AgentMessage::result).toList();
        assertThat(results.get(0)).isEqualTo("[스킬 server-backup (서버 .agents/skills/server-backup)]\n1. ssh_exec로 백업 폴더 확인");
        assertThat(results.get(1)).contains("UNKNOWN_SKILL", "쓸 수 있는 스킬: server-backup");
    }

    @Test
    void S1_pa가_보낸_프로젝트_스킬이_같은_이름의_서버_스킬보다_먼저() throws Exception {
        serverSkill("deploy", "---\ndescription: 서버 배포\n---\n서버 절차\n");
        fakeModel.reply(ModelReply.toolCalls(new ToolCallRequest("c1", "skill_view", "{\"name\":\"deploy\"}")))
                .reply(ModelReply.text("확인"));
        try (TestWsClient cli = TestWsClient.connect(port, "test-token")) {
            cli.send(JSON.writeValueAsString(java.util.Map.of("type", "session.start", "client", java.util.Map.of(
                    "type", "cli", "version", "0.5.0", "protocol", 2, "tools", List.of("file_read"),
                    "workspace", java.util.Map.of("name", "proj", "os", "darwin", "shell", "zsh"),
                    "skills", List.of(java.util.Map.of("dir", "deploy", "content",
                            "---\ndescription: 프로젝트 배포\n---\n프로젝트 절차\n"),
                            java.util.Map.of("dir", "win-build", "content", "---\ndescription: 윈도우 빌드\nos: windows\n---\nW"))))));
            cli.await("session.started");
            send(cli, "배포해");
            cli.await("chat.reply");
        }
        assertThat(fakeModel.invocations().get(0).systemPrompt()).contains("- deploy: 프로젝트 배포 (프로젝트)")
                .doesNotContain("서버 배포").doesNotContain("win-build");
        assertThat(fakeModel.invocations().get(1).history().stream().filter(m -> m.role() == Role.TOOL)
                .map(AgentMessage::result).findFirst().orElseThrow())
                .isEqualTo("[스킬 deploy (프로젝트 .agents/skills/deploy)]\n프로젝트 절차");
    }
}
