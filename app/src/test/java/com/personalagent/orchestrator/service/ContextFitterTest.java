package com.personalagent.orchestrator.service;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import org.junit.jupiter.api.Test;

import com.personalagent.TestProps;
import com.personalagent.model.dto.AgentMessage;
import com.personalagent.model.dto.Role;
import com.personalagent.model.dto.ToolCallRequest;
import com.personalagent.orchestrator.dto.LoopSpec;

/** ContextFitter: 컨텍스트 32768, 예산 60%(19660), 목표 45%(14745) 기준. */
class ContextFitterTest {

    final ContextFitter fitter = new ContextFitter(TestProps.create(Path.of(".")));
    final LoopSpec spec = new LoopSpec("local", "sys", List.of(), 10);

    /** ASCII 8000자 ≈ 2400토큰짜리 도구 결과를 가진 대화 1개 (USER, ASSISTANT(tool_call), TOOL, ASSISTANT). */
    static List<AgentMessage> turn(int n) {
        String id = "c" + n;
        return List.of(
                AgentMessage.user("질문 " + n),
                AgentMessage.assistant(null, List.of(new ToolCallRequest(id, "file_read", "{\"path\":\"f" + n + "\"}"))),
                AgentMessage.tool(id, "file_read", "x".repeat(8000)),
                AgentMessage.assistant("답 " + n, List.of()));
    }

    static List<AgentMessage> turns(int count) {
        List<AgentMessage> all = new ArrayList<>();
        for (int i = 0; i < count; i++) {
            all.addAll(turn(i));
        }
        return all;
    }

    @Test
    void 예산_이하면_그대로() {
        List<AgentMessage> history = turns(3);
        assertThat(fitter.fit(spec, history, false)).isEqualTo(history);
    }

    @Test
    void 넘으면_오래된_대화의_도구_결과부터_대화_단위로_생략하고_원본은_유지() {
        List<AgentMessage> history = turns(10);          // 약 24000토큰
        history.add(AgentMessage.user("이번 질문"));
        List<AgentMessage> copy = List.copyOf(history);

        List<AgentMessage> fitted = fitter.fit(spec, history, false);

        assertThat(history).isEqualTo(copy);              // 원본 불변
        assertThat(ContextFitter.total(fitted)).isLessThanOrEqualTo(14745);
        assertThat(fitted).hasSameSizeAs(history);         // 생략만으로 충분 → 대화 제거 없음
        List<AgentMessage> tools = fitted.stream().filter(m -> m.role() == Role.TOOL).toList();
        assertThat(tools.getFirst().result()).startsWith("[이전 도구 결과 생략 (원래 8000자)");
        assertThat(tools.getLast().result()).isEqualTo("x".repeat(8000));   // 최근 대화는 유지
        // tool_call과 TOOL 짝 유지
        assertThat(tools).extracting(AgentMessage::toolCallId).doesNotContainNull();
        assertThat(fitted.getLast().text()).isEqualTo("이번 질문");
    }

    @Test
    void 생략으로도_부족하면_오래된_대화를_통째로_제거() {
        List<AgentMessage> history = new ArrayList<>();
        for (int i = 0; i < 40; i++) {                    // 긴 사용자·답변 텍스트 (도구 결과 아님)
            history.add(AgentMessage.user("질문".repeat(300)));
            history.add(AgentMessage.assistant("답변".repeat(300), List.of()));
        }
        history.add(AgentMessage.user("이번 질문"));

        List<AgentMessage> fitted = fitter.fit(spec, history, false);

        assertThat(ContextFitter.total(fitted)).isLessThanOrEqualTo(14745);
        assertThat(fitted.size()).isLessThan(history.size());
        assertThat(fitted.getFirst().role()).isEqualTo(Role.USER);   // 대화 경계에서 시작
        assertThat(fitted.getLast().text()).isEqualTo("이번 질문");
    }

    @Test
    void 현재_요청만으로_넘치면_이전_단계_결과를_생략하고_최근_단계는_자름() {
        List<AgentMessage> history = new ArrayList<>();
        history.add(AgentMessage.user("큰 작업"));
        for (int i = 0; i < 12; i++) {
            history.add(AgentMessage.assistant(null, List.of(new ToolCallRequest("c" + i, "file_read", "{}"))));
            history.add(AgentMessage.tool("c" + i, "file_read", "가".repeat(3000)));   // 한글 3000자 ≈ 3000토큰
        }

        List<AgentMessage> fitted = fitter.fit(spec, history, false);

        assertThat(ContextFitter.total(fitted)).isLessThanOrEqualTo(14745);
        assertThat(fitted.get(2).result()).startsWith("[이전 도구 결과 생략");
        assertThat(fitted.getLast().result()).doesNotStartWith("[이전 도구 결과 생략");   // 최근 결과는 생략 대신 유지/자름
        assertThat(fitted.getFirst().text()).isEqualTo("큰 작업");
    }

    @Test
    void aggressive는_예산_이하여도_절반_목표로_줄임() {
        List<AgentMessage> history = turns(6);            // 약 14400토큰: 일반 예산 이하
        history.add(AgentMessage.user("이번"));
        assertThat(fitter.fit(spec, history, false)).isEqualTo(history);
        assertThat(ContextFitter.total(fitter.fit(spec, history, true))).isLessThanOrEqualTo(14745 / 2);
    }

    @Test
    void 토큰_추정은_ASCII와_한글을_구분() {
        assertThat(ContextFitter.estimateTokens("a".repeat(100))).isEqualTo(30);
        assertThat(ContextFitter.estimateTokens("가".repeat(100))).isEqualTo(100);
        assertThat(ContextFitter.estimateTokens(null)).isZero();
    }

    @Test
    void L1_대화를_빼면_남은_첫_사용자_메시지_앞에_요청과_도구를_한_줄로_남기고_현재_요청은_그대로() {
        List<AgentMessage> history = new ArrayList<>();
        for (int i = 0; i < 40; i++) {
            history.add(AgentMessage.user("요청 " + i + " " + "질문".repeat(300)));
            history.add(AgentMessage.assistant(null, List.of(
                    new ToolCallRequest("e" + i, "file_edit", "{\"path\":\"src/F" + (i % 4) + ".java\",\"old_str\":\"a\"}"),
                    new ToolCallRequest("s" + i, "shell_exec", "{\"command\":\"make\"}"))));
            history.add(AgentMessage.tool("e" + i, "file_edit", "{\"replaced\":1}"));
            history.add(AgentMessage.tool("s" + i, "shell_exec", "{\"exit_code\":0}"));
            history.add(AgentMessage.assistant("답변".repeat(300), List.of()));
        }
        String current = "이번 질문 " + "내용".repeat(200);
        history.add(AgentMessage.user(current));

        List<AgentMessage> fitted = fitter.fit(spec, history, false);

        assertThat(ContextFitter.total(fitted)).isLessThanOrEqualTo(14745);
        String first = fitted.getFirst().text();
        assertThat(first).startsWith("[앞의 대화 ").contains("개는 컨텍스트 한도로 뺐습니다. 요청: \"요청 ")
                .contains(" · 도구: file_edit ").contains("회(src/F0.java, src/F1.java, src/F2.java), shell_exec ");
        assertThat(first.substring(0, first.indexOf("\n\n"))).hasSizeLessThanOrEqualTo(ContextFitter.NOTE_CHARS);
        assertThat(first.substring(first.indexOf("\n\n") + 2)).startsWith("요청 ");
        assertThat(fitted.getLast().text()).isEqualTo(current);   // 현재 요청의 사용자 메시지는 그대로
        assertThat(history.getFirst().text()).startsWith("요청 0 ");   // 원본 불변
    }

    @Test
    void L1_기록은_요청_최근_5개까지_40자로_자르고_500자_안() {
        List<AgentMessage> removed = new ArrayList<>();
        for (int i = 0; i < 8; i++) {
            removed.add(AgentMessage.user("요청" + i + " " + "긴".repeat(60)));
        }
        String note = ContextFitter.omittedNote(removed, 8);
        assertThat(note).startsWith("[앞의 대화 8개는 컨텍스트 한도로 뺐습니다. 요청: \"요청7 " + "긴".repeat(36) + "…\", \"요청6")
                .doesNotContain("요청2").endsWith("]").hasSizeLessThanOrEqualTo(500);
        assertThat(ContextFitter.omittedNote(List.of(AgentMessage.assistant("x", List.of())), 1))
                .isEqualTo("[앞의 대화 1개는 컨텍스트 한도로 뺐습니다.]");
    }
}
