package com.personalagent.config;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import jakarta.validation.Valid;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotEmpty;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Positive;
import jakarta.validation.constraints.PositiveOrZero;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.ConstructorBinding;
import org.springframework.core.io.ClassPathResource;
import org.springframework.core.io.Resource;
import org.springframework.validation.annotation.Validated;

/**
 * {@code agent.*} 설정. 필수값 누락이나 규칙 위반 시 애플리케이션 시작을 실패시킨다.
 * worker의 tools가 등록된 tool인지, tool 이름과 겹치지 않는지는 WorkerRegistry가 시작 시 검증한다.
 */
@Validated
@ConfigurationProperties("agent")
public record AgentProperties(
        @NotBlank String orchestratorId,
        @NotBlank String agentId,
        @Valid @NotNull Auth auth,
        @NotBlank String defaultModel,
        @NotEmpty List<@Valid ModelConfig> models,
        @Valid @NotNull Prompts prompts,
        @Valid @NotNull Loop loop,
        @Valid @NotNull ModelCall modelCall,
        @Valid @NotNull History history,
        @Valid @NotNull Approval approval,
        @Valid @NotNull Session session,
        @Valid @NotNull WorkerCall workerCall,
        @Valid @NotNull Tools tools,
        @Valid @NotNull ClientTools clientTools,
        @Valid @NotNull Mcp mcp,
        Map<String, @Valid Worker> workers) {

    public AgentProperties {
        workers = workers == null ? Map.of() : Map.copyOf(workers);
        for (Map.Entry<String, Worker> e : workers.entrySet()) {
            if (!e.getKey().startsWith("worker_")) {
                throw new IllegalArgumentException("worker 이름은 worker_로 시작해야 합니다: " + e.getKey());
            }
            if (loop != null && loop.requestTimeout() != null && e.getValue() != null
                    && e.getValue().timeout() != null
                    && e.getValue().timeout().compareTo(loop.requestTimeout()) >= 0) {
                throw new IllegalArgumentException(
                        "worker timeout은 loop.request-timeout보다 작아야 합니다: " + e.getKey());
            }
        }
        if (models != null && defaultModel != null
                && models.stream().noneMatch(m -> m != null && defaultModel.equals(m.name()))) {
            throw new IllegalArgumentException("default-model이 models에 없습니다: " + defaultModel);
        }
        if (models != null && history != null) {
            for (ModelConfig m : models) {
                // 입력은 contextSize × budgetRatio까지 쓰므로, 출력은 나머지에 들어가야 한다
                int room = (int) (m.contextSize() * (1 - history.budgetRatio()));
                if (m.maxOutputTokens() > room) {
                    throw new IllegalArgumentException("models[" + m.name() + "].max-output-tokens("
                            + m.maxOutputTokens() + ")는 context-size × (1 - history.budget-ratio) = " + room
                            + " 이하여야 합니다");
                }
            }
        }
    }

    /** 이름으로 모델 설정 조회. */
    public Optional<ModelConfig> findModel(String name) {
        return models.stream().filter(m -> m.name().equals(name)).findFirst();
    }

    /** 단일 사용자 정적 토큰 인증. */
    public record Auth(@NotBlank String userId, @NotBlank String token) {
        @Override
        public String toString() {
            return "Auth[userId=" + userId + ", token=***]";
        }
    }

    /**
     * OpenAI 호환 모델 서버 설정. 샘플링 값은 생략하면 서버 기본값을 쓴다.
     *
     * @param contextSize     모델 서버의 컨텍스트 크기(토큰). 이력을 줄이는 기준이며 llama-server의 -c와 같아야 한다
     * @param stream          true면 응답을 스트리밍으로 받는다 (OpenAiStreamingModelStrategy). 생략하면 false
     * @param maxOutputTokens 응답 1건의 최대 토큰 (요청의 max_tokens). 넘으면 응답이 잘린다
     */
    public record ModelConfig(@NotBlank String name, @NotBlank String baseUrl, @NotBlank String model,
                              Double temperature, Double topP, Integer topK, @Positive Integer contextSize,
                              Boolean stream, @Min(256) Integer maxOutputTokens) {

        /** contextSize를 지정하지 않으면 사용하는 값. */
        public static final int DEFAULT_CONTEXT_SIZE = 16384;

        /** maxOutputTokens를 지정하지 않으면 사용하는 값. */
        public static final int DEFAULT_MAX_OUTPUT_TOKENS = 4096;

        @ConstructorBinding
        public ModelConfig {
            contextSize = contextSize == null ? DEFAULT_CONTEXT_SIZE : contextSize;
            stream = stream != null && stream;
            maxOutputTokens = maxOutputTokens == null ? DEFAULT_MAX_OUTPUT_TOKENS : maxOutputTokens;
        }

        /** 스트리밍·출력 한도를 기본값으로 둔다. */
        public ModelConfig(String name, String baseUrl, String model, Double temperature, Double topP, Integer topK,
                           Integer contextSize) {
            this(name, baseUrl, model, temperature, topP, topK, contextSize, null, null);
        }
    }

    /**
     * 시스템 프롬프트 위치. main: 웹 세션, cli: CLI 세션, mcp: MCP 작업, mcpHost: 작업 호스트(pa host)에서 실행하는 MCP 작업.
     * mcpHost를 생략하면 classpath:prompts/main-mcp-host.md.
     */
    public record Prompts(@NotNull Resource main, @NotNull Resource cli, @NotNull Resource mcp, Resource mcpHost) {

        @ConstructorBinding
        public Prompts {
            mcpHost = mcpHost == null ? new ClassPathResource("prompts/main-mcp-host.md") : mcpHost;
        }

        /** 작업 호스트 프롬프트를 기본값으로 둔다. */
        public Prompts(Resource main, Resource cli, Resource mcp) {
            this(main, cli, mcp, null);
        }
    }

    /** 메인 루프 설정. */
    public record Loop(@Positive int maxSteps, @NotNull Duration requestTimeout) {}

    /**
     * 모델 호출 재시도·시간 제한·동시성 설정.
     *
     * @param readTimeout   비스트리밍: 응답 전체를 기다리는 시간
     * @param idleTimeout   스트리밍: 청크 사이 최대 간격 (첫 청크 전 프롬프트 처리 포함). 생략하면 180초
     * @param maxConcurrent 동시에 보내는 모델 호출 수 (llama-server --parallel과 같게). 생략하면 1
     */
    public record ModelCall(@PositiveOrZero int maxRetries, @NotNull Duration backoff,
                            @NotNull Duration readTimeout, Duration idleTimeout, @Positive Integer maxConcurrent) {

        @ConstructorBinding
        public ModelCall {
            idleTimeout = idleTimeout == null ? Duration.ofSeconds(180) : idleTimeout;
            maxConcurrent = maxConcurrent == null ? 1 : maxConcurrent;
            if (idleTimeout.isZero() || idleTimeout.isNegative()) {
                throw new IllegalArgumentException("model-call.idle-timeout은 0보다 커야 합니다");
            }
        }

        /** 스트리밍·동시성 설정을 기본값으로 둔다. */
        public ModelCall(int maxRetries, Duration backoff, Duration readTimeout) {
            this(maxRetries, backoff, readTimeout, null, null);
        }
    }

    /**
     * 모델에 전달하는 이력.
     *
     * @param maxMessages     DB에서 읽는 최근 메시지 수
     * @param budgetRatio     모델 입력 추정 토큰이 contextSize의 이 비율을 넘으면 이력을 줄인다
     * @param trimTargetRatio 줄일 때 목표 비율 (budgetRatio보다 낮게 두어 매 호출마다 다시 줄이지 않게 함)
     */
    public record History(@Positive int maxMessages, double budgetRatio, double trimTargetRatio) {
        public History {
            if (!(trimTargetRatio > 0 && trimTargetRatio < budgetRatio && budgetRatio < 1)) {
                throw new IllegalArgumentException("0 < history.trim-target-ratio < history.budget-ratio < 1 이어야 합니다");
            }
        }
    }

    /** 위험 도구 승인 대기 시간. */
    public record Approval(@NotNull Duration timeout) {}

    /** Redis 채팅 세션 TTL. */
    public record Session(@NotNull Duration ttl) {}

    /** 완료된 worker_call 보관 기간. */
    public record WorkerCall(@NotNull Duration ttlAfterFinish) {}

    /** 도구 공통 설정. */
    public record Tools(@Positive int maxOutputChars, @NotBlank String workspaceRoot,
                        @Valid @NotNull FileTool file, @Valid @NotNull Ssh ssh) {}

    /**
     * CLI가 로컬에서 실행하는 도구 설정.
     *
     * @param responseGrace   timeout_sec 이후 결과를 더 기다리는 여유
     * @param approvalTimeout CLI 로컬 승인 대기 최대 시간 (위험 도구의 timeout_sec에 더함)
     * @param shellTimeout    shell_exec 기본 제한 시간 (모델이 timeout_sec를 주지 않을 때)
     * @param shellMaxTimeout shell_exec의 timeout_sec로 늘릴 수 있는 최대 시간. 생략하면 20분
     */
    public record ClientTools(@NotNull Duration responseGrace, @NotNull Duration approvalTimeout,
                              @NotNull Duration fileTimeout, @NotNull Duration searchTimeout,
                              @NotNull Duration shellTimeout, Duration shellMaxTimeout) {

        @ConstructorBinding
        public ClientTools {
            shellMaxTimeout = shellMaxTimeout == null ? Duration.ofMinutes(20) : shellMaxTimeout;
            if (shellTimeout != null && shellMaxTimeout.compareTo(shellTimeout) < 0) {
                throw new IllegalArgumentException("client-tools.shell-max-timeout은 shell-timeout보다 작을 수 없습니다");
            }
        }

        /** shell_exec 최대 시간을 기본값으로 둔다. */
        public ClientTools(Duration responseGrace, Duration approvalTimeout, Duration fileTimeout,
                           Duration searchTimeout, Duration shellTimeout) {
            this(responseGrace, approvalTimeout, fileTimeout, searchTimeout, shellTimeout, null);
        }
    }

    /**
     * MCP 서버(/mcp)로 받은 작업 설정.
     *
     * @param token            Bearer 토큰. 비어 있으면 /mcp 요청을 모두 거부한다 (MCP 비활성)
     * @param allowedOrigins   Origin 헤더가 있는 요청은 이 목록에 있을 때만 허용
     * @param approvalMode     위험 도구 처리: caller(호출한 에이전트가 승인) / deny(전부 거절)
     * @param autoApproveTools 승인 없이 실행할 위험 도구. 등록된 위험 도구인지는 McpApprovalGateway가 시작 시 검증한다
     * @param approvalTimeout  승인 대기 최대 시간. 지나면 거절
     * @param taskTimeout      작업 전체 제한 시간 (승인 대기 포함, loop.request-timeout 대신 사용)
     * @param defaultWait      run_task·get_task·respond_approval이 결과를 기다리는 기본 시간
     * @param maxWait          기다리는 시간 상한
     * @param taskTtl          끝난 작업 결과 보관 기간
     * @param maxSteps         MCP 작업의 기본 반복 한도(모델 호출 단계 수, loop.max-steps 대신). 생략하면 20
     * @param maxStepsLimit    run_task의 max_steps로 늘릴 수 있는 상한. 생략하면 50
     * @param readOnlyAutoApprove 작업 호스트가 읽기 전용으로 판정한 셸 명령을 승인 없이 실행할 수 있게 할지
     *                         (run_task의 approve_read_only가 켜져 있을 때). 생략하면 true
     */
    public record Mcp(String token, List<String> allowedOrigins, @NotNull ApprovalMode approvalMode,
                      List<String> autoApproveTools, @NotNull Duration approvalTimeout,
                      @NotNull Duration taskTimeout, @Positive int maxConcurrentTasks,
                      @PositiveOrZero int maxQueuedTasks, @NotNull Duration defaultWait,
                      @NotNull Duration maxWait, @NotNull Duration taskTtl, @Positive Integer maxSteps,
                      @Positive Integer maxStepsLimit, Boolean readOnlyAutoApprove,
                      Map<String, List<String>> toolsets) {

        /** MCP 작업의 위험 도구 처리 방식. */
        public enum ApprovalMode { CALLER, DENY }

        /** run_task의 tools에 쓰는 이름 붙인 도구 묶음 (설정이 없을 때, docs/design/loop-control-design.md 5장). */
        public static final Map<String, List<String>> DEFAULT_TOOLSETS = Map.of(
                "read-only", List.of("file_list", "file_read", "file_search", "chat_search", "chat_read", "skill_view"),
                "code", List.of("file_*", "shell_exec", "process", "worker_file", "chat_search", "chat_read", "skill_view"),
                "server", List.of("ssh_exec", "worker_server", "file_*", "chat_search", "chat_read", "skill_view"));

        @ConstructorBinding
        public Mcp {
            toolsets = toolsets == null || toolsets.isEmpty() ? DEFAULT_TOOLSETS : Map.copyOf(toolsets);
            token = token == null ? "" : token;
            allowedOrigins = allowedOrigins == null ? List.of() : List.copyOf(allowedOrigins);
            autoApproveTools = autoApproveTools == null ? List.of() : List.copyOf(autoApproveTools);
            maxSteps = maxSteps == null ? 20 : maxSteps;
            maxStepsLimit = maxStepsLimit == null ? 50 : maxStepsLimit;
            readOnlyAutoApprove = readOnlyAutoApprove == null || readOnlyAutoApprove;
            if (maxStepsLimit < maxSteps) {
                throw new IllegalArgumentException("mcp.max-steps-limit은 mcp.max-steps보다 작을 수 없습니다");
            }
            if (approvalTimeout != null && taskTimeout != null && approvalTimeout.compareTo(taskTimeout) >= 0) {
                throw new IllegalArgumentException("mcp.approval-timeout은 mcp.task-timeout보다 작아야 합니다");
            }
            if (defaultWait != null && maxWait != null && defaultWait.compareTo(maxWait) > 0) {
                throw new IllegalArgumentException("mcp.default-wait은 mcp.max-wait보다 클 수 없습니다");
            }
        }

        /** 반복 한도·읽기 전용 자동 승인을 기본값으로 둔다. */
        public Mcp(String token, List<String> allowedOrigins, ApprovalMode approvalMode, List<String> autoApproveTools,
                   Duration approvalTimeout, Duration taskTimeout, int maxConcurrentTasks, int maxQueuedTasks,
                   Duration defaultWait, Duration maxWait, Duration taskTtl) {
            this(token, allowedOrigins, approvalMode, autoApproveTools, approvalTimeout, taskTimeout,
                    maxConcurrentTasks, maxQueuedTasks, defaultWait, maxWait, taskTtl, null, null, null, null);
        }

        /** 토큰이 설정되어 MCP를 쓸 수 있는지. */
        public boolean enabled() {
            return !token.isBlank();
        }

        @Override
        public String toString() {
            return "Mcp[enabled=" + enabled() + ", approvalMode=" + approvalMode
                    + ", autoApproveTools=" + autoApproveTools + ", token=***]";
        }
    }

    /** 파일 도구 설정. */
    public record FileTool(@NotNull Duration timeout, @Positive long maxReadBytes) {}

    /** SSH 도구 설정. */
    public record Ssh(@NotNull Duration timeout, @NotBlank String knownHosts,
                      Map<String, @Valid SshHost> hosts) {
        public Ssh {
            hosts = hosts == null ? Map.of() : Map.copyOf(hosts);
        }
    }

    /** SSH 접속 대상 호스트. */
    public record SshHost(@NotBlank String hostname, @Positive int port, @NotBlank String username,
                          @NotBlank String privateKey) {}

    /** Worker 설정. */
    public record Worker(@NotBlank String description, @NotNull Resource systemPrompt,
                         @NotEmpty List<String> tools, @Positive int maxSteps, @NotNull Duration timeout) {}
}
