# 모델 응답 스트리밍 상세 설계서 (구현용)

> 기존 상세 설계서(`personal-agent-detailed-design.md`)와 `chat-history-mcp-design.md`를 확장합니다. 여기 정의되지 않은 내용은 기존 설계서를 따릅니다.
> 기존 설계서 0장(구현 에이전트 지침)을 그대로 적용하고, 결정 사항은 `docs/architecture/IMPLEMENTATION_NOTES.md`에 기록합니다.
>
> **구현 상태 (2026-10-15)**: S1~S3, S5 구현 완료(기본값은 `LLAMA_STREAM=false`). S0(운영 llama-server 확인)과 S4(운영 전환)가 남았습니다. 설계와 다르게 한 부분은 `IMPLEMENTATION_NOTES.md`의 "모델 응답 스트리밍과 실시간 표시".

## 1. 개요

### 1.1 배경: 2026-10-14 장애

Claude Code가 MCP로 맡긴 작업이 `MODEL_UNAVAILABLE`로 실패했습니다.

| 출처 | 기록 |
|---|---|
| app 로그 | 요청 2건(스레드 2개)이 각각 `model unavailable (attempt 1/3): 모델 서버 연결 실패: Request failed` → 정확히 2분 뒤 `attempt 2/3` (22:47:21 → 22:49:22, 22:53:43 → 22:55:44). 세 번째 실패는 로그에 남지 않음 |
| llama 로그 | 마지막 시도로 보이는 task 14075가 약 22 tok/s로 2,650토큰을 생성하던 중, 시작 약 120초 만에 `stop: cancel task` (앱이 연결을 끊음. 그때 n_tokens 6,538) |

**원인**: 지금은 응답을 스트리밍하지 않으므로 응답 생성이 모두 끝나야 첫 바이트가 옵니다. 그래서 `read-timeout`(당시 120초)이 사실상 **응답 생성 전체 시간 제한**이 됩니다. 120초 × 22 tok/s ≈ 2,650토큰을 넘는 응답(긴 `file_write` 인자 등)은 항상 실패하고, 재시도는 같은 응답을 처음부터 다시 만들다 같은 지점에서 끊깁니다.

임시 조치(`6e62471`)는 한도를 300초(약 6,600토큰)로 옮기고 시간 초과 재시도를 없앴을 뿐, "긴 응답 = 실패" 구조는 그대로입니다. 또한 그 커밋의 안내 문구("작업을 더 작게 나눠 요청하세요")는 예외 메시지에만 있고, 웹·CLI·MCP에는 기본 문구("모델 서버가 응답하지 않습니다")가 나갑니다(4.6에서 정리).

### 1.2 목표

| 목표 | 기준 |
|---|---|
| 진행 중인 응답은 끊지 않음 | 청크가 계속 오면 응답 길이·시간과 무관하게 성공 |
| 멈춘 모델 서버는 빨리 감지 | 청크 사이 간격이 `idle-timeout`(기본 180초)을 넘으면 중단 |
| 폭주 출력은 토큰 수로 제한 | `max-output-tokens`(기본 8,192). 넘으면 모델에게 한 번 나눠서 하라고 하고, 또 넘으면 명확한 오류 |
| 다른 요청을 기다리는 시간은 시간 제한에서 제외 | 모델 호출을 앱 안에서 줄 세움 (llama-server는 `--parallel 1`) |
| 진행 상황이 보임 | 웹·CLI 상태 줄, MCP `get_task.progress`. 호출한 에이전트가 "작업 중"과 "멈춤"을 구분 |
| 바로 되돌릴 수 있음 | `LLAMA_STREAM=false`면 지금 방식 그대로 |

### 1.3 범위

- 모델 계층: 스트리밍 어댑터(openai-java 직접 사용), 시간 제한 재구성, 출력 한도, 오류 변환·재시도 규칙
- `ModelRouter`: 모델 호출 동시성 제한
- `AgentLoop`: 출력 한도 초과 처리, 진행 콜백 전달
- 진행 표시: WebSocket `agent.status`의 `detail`, CLI 표시, MCP `get_task`의 `progress`
- 오류 코드 `MODEL_TIMEOUT`·`MODEL_OUTPUT_LIMIT` 추가와 오류 메시지 전달
- 모델 호출마다 관측 로그 1줄
- (선택, S5) 웹·CLI 답변 실시간 표시 `chat.delta`

### 1.4 범위 외

- llama-server 동시 처리 슬롯 늘리기(`--parallel`): 슬롯마다 컨텍스트가 나뉘므로 별도 검토(9장)
- 워커 내부 모델 진행 상황의 MCP 표시 (웹·CLI 상태 줄에는 표시. MCP에는 `tool_running` + 워커 이름으로 보임)
- 끊긴 스트림 이어받기: 재시도는 처음부터 다시 생성
- 웹·CLI 요청 제한 시간(10분)과 MCP 작업 제한 시간(30분) 변경

---

## 2. 현재 구조와 문제

### 2.1 시간 제한이 걸리는 구간

| 구간 | 지금 (비스트리밍) | 변경 후 (스트리밍) |
|---|---|---|
| 다른 요청이 모델을 쓰는 동안 대기 | llama-server 대기열에서 기다리며 `read-timeout`에 포함 | 앱 안에서 대기(4.5). 요청·작업 제한 시간만 적용 |
| 프롬프트 처리 (첫 토큰 전) | `read-timeout`에 포함 | 첫 청크까지 `idle-timeout` |
| 생성 | 전체가 `read-timeout` 안에 끝나야 함 | 청크 사이 간격만 `idle-timeout`. 길이는 `max-output-tokens` |
| 요청 전체 | `loop.request-timeout`(웹·CLI 10분), `mcp.task-timeout`(30분) | 같음 |

### 2.2 Spring AI `stream()`으로는 고쳐지지 않는 이유

Spring AI 2.0.1 소스(`spring-ai-openai-2.0.1-sources.jar`)와 openai-java-core 4.49.0 소스로 확인했습니다.

1. **전체 시간 제한이 그대로 남습니다.** `OpenAiChatModel.buildRequestOptions`는 옵션의 `timeout`(null이면 `AbstractOpenAiOptions.DEFAULT_TIMEOUT` 60초)을 요청마다 `RequestOptions.timeout(Duration)`으로 넣습니다. openai-java는 이를 `Timeout.request`로만 설정하고 `read()`는 기본값으로 `request()`를 따르므로, `SpringAiOpenAiHttpClient.newCall`이 OkHttp `readTimeout`과 `callTimeout`을 같은 값으로 설정합니다. OkHttp `callTimeout`은 응답 본문 읽기까지 포함하므로 **스트리밍해도 전체 시간 제한**이 됩니다.
2. **도구 호출을 만드는 동안에는 아무 신호가 없습니다.** `internalStream`은 도구 호출 청크를 `finish_reason=tool_calls`가 올 때까지 `bufferUntil`로 모았다가 한 번에 내보냅니다. 이번 장애처럼 긴 `file_write` 인자를 만드는 동안 구독자에게 아무것도 오지 않아, 이 단계에서는 멈춤 감지도 진행 표시도 할 수 없습니다.
3. **인터럽트가 읽기를 직접 멈추지 않습니다.** 스트리밍은 비동기 클라이언트(OkHttp 디스패처 스레드)로 읽으므로, 요청 취소·제한 시간으로 에이전트 스레드를 인터럽트해도 읽기 중단은 구독 해제 경로에 의존합니다.

→ openai-java의 **동기 스트리밍**(`createStreaming`)을 가상 스레드에서 직접 읽습니다. 청크를 하나씩 직접 처리하고, OkHttp `readTimeout` = 청크 사이 최대 간격, `callTimeout` = 없음으로 설정합니다. 인터럽트하면 소켓이 닫혀 바로 끝납니다(JDK 21 가상 스레드의 소켓 인터럽트 동작. 8장에서 확인).

---

## 3. 주요 결정

| 항목 | 결정 | 이유 |
|---|---|---|
| 스트리밍 구현 | openai-java 동기 스트리밍을 직접 쓰는 `OpenAiStreamingModelStrategy` | 2.2 |
| HTTP 클라이언트 | Spring AI에 포함된 `SpringAiOpenAiHttpClient` + `ClientOptions` + `OpenAIClientImpl` | `openai-java-client-okhttp`를 추가하면 Spring AI가 가져오는 openai-java-core 버전(지금 4.49.0)과 따로 맞춰야 함 |
| 기존 어댑터 | `SpringAiOpenAiModelStrategy`는 그대로 두고 `stream: false`일 때 사용 | 문제가 생기면 설정만으로 되돌림. 안정화 후 제거 여부 결정(S6) |
| 시간 제한 | 청크 사이 `idle-timeout` 180초, 전체 시간 제한 없음 | 생성 중에는 약 45ms마다 청크가 옴(22 tok/s). 첫 청크 전 프롬프트 처리(입력 예산 최대 약 19.6k토큰, 실측 약 265 tok/s → 약 75초)를 포함해도 여유가 있음 |
| 출력 한도 | `max_tokens` = `max-output-tokens`(기본 8,192, 22 tok/s로 약 6분) | 전체 시간 제한을 없앤 대신 폭주 출력(반복 등)의 상한. 지금은 한도가 없어 컨텍스트가 찰 때까지 생성될 수 있음 |
| 한도 초과 | 잘린 응답은 저장·실행하지 않고 1회 되묻기. 또 넘으면 `MODEL_OUTPUT_LIMIT` | 잘린 도구 인자는 실행할 수 없음. 모델이 나눠서 하면 작업이 이어짐 |
| 재시도 | 연결 실패·5xx·도중 끊김은 재시도(처음부터 다시). 시간 초과·한도 초과는 재시도 안 함 | 같은 요청을 다시 보내도 같은 결과 |
| 동시 호출 | `ModelRouter`의 공정 세마포어(`max-concurrent`, 기본 1) | llama 대기열에서 기다리는 시간이 `idle-timeout`에 걸리지 않게. 대기 중임을 표시할 수 있음 |
| 진행 전달 | 모델 계층 → `ModelCallListener` → `LoopCallbacks.onModelProgress` → 웹·CLI `agent.status`의 `detail`(1초에 1번 이하), MCP `progress`(5초에 1번 이하 저장) | 새 메시지 형식 없이 기존 클라이언트에서도 보임(웹은 이미 `detail`을 표시, 예전 CLI는 무시) |
| 오류 코드 | `MODEL_TIMEOUT`, `MODEL_OUTPUT_LIMIT` 추가 | 원인에 따라 대응(다시 시도 / 나눠서 요청)이 다름. 클라이언트는 코드별 처리 없이 `[code] message`로 표시하므로 하위 호환 |
| 답변 실시간 표시 | 선택 단계(S5). 기본은 하지 않음 | 도구 호출 문법과 되묻기로 버려지는 답변 처리가 필요해 범위가 큼 |

---

## 4. 설계

### 4.1 구성

```mermaid
flowchart LR
    Loop["AgentLoop"] -->|"call(..., listener)"| Router["ModelRouter<br/>동시 호출 제한 · 재시도"]
    Router -->|"stream: true"| Stream["OpenAiStreamingModelStrategy"]
    Router -.->|"stream: false"| Legacy["SpringAiOpenAiModelStrategy<br/>(기존)"]
    Stream -->|"POST /v1/chat/completions<br/>stream: true"| Llama[("llama-server")]
    Llama -->|"SSE 청크"| Stream
    Stream -->|"ModelProgress"| Loop
    Loop -->|"onModelProgress"| CB["LoopCallbacks"]
    CB -->|"agent.status detail<br/>(1초에 1번 이하)"| Clients["웹 · CLI"]
    CB -->|"progress<br/>(5초에 1번 이하 저장)"| Mcp["McpTask → get_task"]
```

| 패키지 | 클래스 | 역할 |
|---|---|---|
| `model` | `ModelCallListener`, `ModelProgress` | 진행 콜백 (신규) |
| `model` | `ModelOutputLimitException` | `finish_reason=length` (신규) |
| `model` | `ModelTimeoutException` | 기존(`6e62471`). 메시지만 정리 |
| `model.openai` | `OpenAiStreamingModelStrategy` | 스트리밍 어댑터 (신규). openai-java 타입은 이 패키지 밖으로 노출하지 않음 |
| `model.openai` | `OpenAiCompat` | 두 어댑터 공통: `/v1` 붙이기, arguments 정리, 오류 변환 (`SpringAiOpenAiModelStrategy`에서 옮김) |
| `orchestrator` | `ProgressThrottle` | 진행 알림 빈도 제한 (신규) |
| `orchestrator` | `RunObserver` | 관찰자 (`Consumer<AgentMessage>` 대체) |

### 4.2 모델 계층 인터페이스

```java
/** 모델 호출 진행 알림. 호출 스레드에서 불리며, 구현은 가볍고 예외를 던지지 않아야 한다. */
public interface ModelCallListener {
    ModelCallListener NONE = p -> { };
    void onProgress(ModelProgress progress);
}

/**
 * @param phase    WAITING(다른 호출 대기) / PROMPT(요청 보냄, 첫 청크 전) / REASONING / TEXT / TOOL_CALL
 * @param toolName TOOL_CALL일 때 만들고 있는 도구 이름, 그 외 null
 * @param chars    이번 호출에서 지금까지 받은 글자 수 (답변 + 생각 + 도구 인자)
 */
public record ModelProgress(Phase phase, String toolName, long chars) {
    public enum Phase { WAITING, PROMPT, REASONING, TEXT, TOOL_CALL }
}
```

`ModelStrategy`에 리스너를 받는 메서드를 기본 구현으로 추가합니다. 기존 구현(`SpringAiOpenAiModelStrategy`, 테스트의 `FakeModelStrategy`)은 바꾸지 않아도 되고, 비스트리밍 어댑터는 진행 알림을 보내지 않습니다(상태 줄은 지금처럼 "생각 중…").

```java
default ModelReply call(String systemPrompt, List<AgentMessage> history, List<ToolDefinition> tools,
                        ModelCallListener listener) {
    return call(systemPrompt, history, tools);
}
```

`ModelRouter.call`과 `AgentLoop.callModel`도 리스너를 받게 바꾸고, 기존 시그니처는 `NONE`으로 위임합니다.

### 4.3 `OpenAiStreamingModelStrategy`

**클라이언트** (생성자에서 1번 만듦):

```java
Timeout timeout = Timeout.builder()
        .connect(Duration.ofSeconds(10))
        .read(modelCall.idleTimeout())    // 청크 사이 최대 간격. 첫 청크 전(프롬프트 처리)도 포함
        .write(Duration.ofSeconds(30))
        .request(Duration.ZERO)           // 전체 시간 제한 없음: max_tokens와 요청·작업 제한 시간이 상한
        .build();
HttpClient http = SpringAiOpenAiHttpClient.builder()
        .timeout(timeout)
        // Spring AI의 인증 없는 모드와 같게: 자리표시 키를 넣고 헤더는 지운다
        .interceptor(chain -> chain.proceed(chain.request().newBuilder().removeHeader("Authorization").build()))
        .build();
OpenAIClient client = new OpenAIClientImpl(ClientOptions.builder()
        .httpClient(http)
        .baseUrl(OpenAiCompat.apiBaseUrl(config.baseUrl()))
        .apiKey("no-auth")
        .timeout(timeout)                 // 요청별 기본값도 같은 Timeout이어야 read와 request가 분리된 채 유지된다
        .maxRetries(0)                    // 재시도는 ModelRouter
        .build());
```

**요청 본문**: 지금 어댑터가 보내는 내용과 같고, 아래만 다릅니다(R12로 검증).

| 필드 | 값 |
|---|---|
| `stream` | `true` (`createStreaming`이 설정) |
| `stream_options.include_usage` | `true` (관측 로그용. llama-server가 지원하지 않아도 동작) |
| `max_tokens` | `max-output-tokens` (비스트리밍 어댑터에도 같은 값을 적용) |
| `top_k` | 지금처럼 본문에 직접 추가 (`putAdditionalBodyProperty`) |
| 메시지·도구 | `toSpringMessages`와 같은 규칙: system → user / assistant(tool_calls, arguments 정리) / tool. 도구는 function 정의(이름·설명·JSON 스키마) |

**스트림 처리**:

```java
listener.onProgress(PROMPT);
try (StreamResponse<ChatCompletionChunk> stream = client.chat().completions().createStreaming(params)) {
    stream.stream().forEach(chunk -> {
        accumulator.accumulate(chunk);
        progress.add(chunk);                 // 단계(REASONING/TEXT/TOOL_CALL), 도구 이름, 글자 수
        notify(listener, progress.current()); // 리스너 예외는 잡아서 debug 로그
    });
} catch (RuntimeException e) {
    throw OpenAiCompat.translate(e, progress);   // 4.4
}
// finish_reason이 없으면 ModelUnavailableException, length면 ModelOutputLimitException
return toModelReply(accumulator.chatCompletion());   // 지금과 같은 규칙: ToolCallMarkup 제거, 도구 호출이 있으면 공백 답변은 null
```

- 누적은 openai-java `ChatCompletionAccumulator`를 씁니다. llama-server 청크(사용량만 담긴 마지막 청크 등)를 처리하지 못하면(8장) 인덱스별로 content·tool_calls를 모으는 누적기를 직접 만들고 노트에 기록합니다.
- 생각(`reasoning_content`, 추가 속성) 델타는 진행 글자 수에만 넣고 답변에는 넣지 않습니다(지금과 같음).
- `try-with-resources`로 항상 스트림을 닫습니다. 연결이 닫히면 llama-server가 생성을 멈춥니다(`srv stop: cancel task`. 8장에서 확인).

### 4.4 오류 변환과 재시도

`OpenAiCompat.translate`(두 어댑터 공통). 위에서부터 판단합니다.

| 상황 | 감지 | 변환 | `ModelRouter` 재시도 |
|---|---|---|---|
| 요청 취소·제한 시간 | 호출 스레드 인터럽트 상태 | `AgentException(REQUEST_TIMEOUT)` (기존) | 안 함 |
| 청크 간격 초과 (첫 청크 전 포함) | 원인 체인에 `InterruptedIOException` (`SocketTimeoutException` 포함) | `ModelTimeoutException` | 안 함 |
| 출력 한도 | `finish_reason=length` | `ModelOutputLimitException` | 안 함 (루프가 처리, 4.6) |
| 컨텍스트 초과 | HTTP 400 `exceed_context_size_error`, 또는 같은 type의 SSE `error` 이벤트 | `ContextExceededException` (기존) | 기존대로 이력을 줄여 1회 |
| 서버 오류 | HTTP 5xx | `ModelUnavailableException` | 함 |
| 스트림 중 SSE `error` 이벤트 (컨텍스트 초과 외) | `SseException` (상태 코드는 스트림 응답의 200이므로 type·메시지로 판단) | `ModelUnavailableException` | 함 |
| 연결 실패·도중 끊김 | 그 밖의 `IOException`/`OpenAIIoException` | `ModelUnavailableException` | 함 (처음부터 다시, 부분 출력은 버림) |
| `finish_reason` 없이 스트림이 끝남 | 누적 결과에 종료 사유 없음 | `ModelUnavailableException` | 함 |
| 그 밖 | — | `AgentException(INTERNAL_ERROR)` | 안 함 |

`ModelTimeoutException` 메시지에는 어느 단계에서 멈췄는지 넣습니다. 예: "모델 응답이 180초 동안 멈춰 중단했습니다 (첫 응답 전)", "... (file_write 인자 작성 중, 9,800자 받음)".

### 4.5 모델 호출 동시성 (`ModelRouter`)

- 모든 모델 호출이 공정 세마포어 `new Semaphore(modelCall.maxConcurrent(), true)` 하나를 함께 씁니다(모델 서버가 하나).
- 시도마다 `tryAcquire()`가 실패하면 `WAITING` 진행을 알리고 `acquire()`로 기다립니다. 인터럽트되면 `AgentException(REQUEST_TIMEOUT)`. 호출이 끝나면(성공·실패 모두) `finally`에서 반납합니다.
- 재시도 백오프 동안에는 허가를 반납한 상태입니다(다른 호출이 진행 가능).
- 대기 시간에는 별도 제한이 없습니다. 요청 제한 시간(웹·CLI 10분)·작업 제한 시간(MCP 30분)의 인터럽트로 끝납니다.
- 메인 루프와 워커, 웹·CLI·MCP 요청이 모두 같은 대기열을 씁니다. 여러 루프의 모델 호출이 번갈아 실행될 수 있는데, 지금 llama-server 대기열에서 일어나는 일과 같습니다.

### 4.6 루프 처리 (`AgentLoop`)와 오류 메시지

**출력 한도 초과**: `callModel`에서 `ModelOutputLimitException`을 받으면

1. 이번 요청에서 처음이고 남은 단계가 있으면, 잘린 응답은 버리고(저장·실행하지 않음) 저장하지 않는 USER 메시지 `OUTPUT_LIMIT_NUDGE`를 이력에 넣은 뒤 다음 단계로 진행합니다. (`ChangeClaimDetector.NUDGE`와 같은 방식)
   > 직전 응답이 출력 한도(약 {max}토큰)를 넘어 잘렸고, 저장·실행되지 않았습니다. 더 짧게 답하거나, 큰 파일은 한 번에 쓰지 말고 여러 번에 나눠 작성하세요.
2. 두 번째면 `AgentException(MODEL_OUTPUT_LIMIT)`으로 끝냅니다.
3. 거절 뒤 보고(`reportAfterRejection`)에서 넘으면 `REJECTED_FALLBACK` 문구를 씁니다.

워커 루프도 같은 규칙입니다. 워커가 `MODEL_OUTPUT_LIMIT`로 끝나면 지금처럼 `WORKER_FAILED` 도구 결과가 됩니다.

**오류 코드**:

| 코드 | 기본 문구 | 매핑 |
|---|---|---|
| `MODEL_TIMEOUT` (신규) | 모델 응답이 너무 오래 멈춰 중단했습니다 | `ModelTimeoutException` (하위 클래스이므로 `MODEL_UNAVAILABLE`보다 먼저 검사) |
| `MODEL_OUTPUT_LIMIT` (신규) | 모델 응답이 출력 한도를 넘었습니다. 작업을 나눠 요청하세요 | 루프의 두 번째 초과 |
| `MODEL_UNAVAILABLE` | (기존) | 연결 실패·5xx |

**오류 메시지 전달**: `ErrorCode.messageOf(Throwable)`를 추가합니다. `INTERNAL_ERROR`가 아닌 `AgentException`과 `ModelTimeoutException`은 예외 메시지를, 그 밖은 기본 문구를 돌려줍니다.

- 웹·CLI: `AgentWebSocketHandler.runRequest`는 지금 기본 문구만 보냅니다 → `wsSender.error(sessionId, code, ErrorCode.messageOf(cause))`
- MCP: `McpTaskService.outcome`도 같은 함수를 씁니다.

### 4.7 진행 표시

**전달 경로**

- `LoopCallbacks`에 `default void onModelProgress(ModelProgress progress) { }`를 추가합니다. `AgentLoop`는 모델을 호출할 때마다 이것을 리스너로 넘깁니다.
- 메인 콜백(`OrchestratorService.mainCallbacks`): `ProgressThrottle`(요청마다 1개)을 거쳐 `wsSender.status(sessionId, THINKING, 문구)`를 보내고, 관찰자에게도 전달합니다.
- 관찰자 `Consumer<AgentMessage>`를 `RunObserver`(`accept(AgentMessage)` + `default onModelProgress(ModelProgress)`)로 바꿉니다. 함수형 인터페이스이므로 `task::observe` 같은 기존 메서드 참조는 그대로 쓸 수 있습니다.
- 워커 콜백: 웹·CLI 상태 줄에만 `워커이름: 문구`로 보냅니다(기존 `onStatus` 접두사 규칙). MCP 진행에는 넣지 않습니다.

**빈도 제한 (`ProgressThrottle`)**: 단계나 도구 이름이 바뀌면 바로, 그 밖에는 마지막으로 보낸 뒤 1초(웹·CLI) / 5초(MCP 저장)가 지났을 때만 보냅니다.

**웹·CLI 문구** (`agent.status`의 `state`는 `THINKING` 그대로, `detail`만 채움):

| 단계 | `detail` |
|---|---|
| WAITING | 모델 대기 중 (다른 요청 처리 중) |
| PROMPT | 입력 읽는 중 |
| REASONING | 생각 정리 중 · 1,234자 |
| TEXT | 답변 작성 중 · 1,234자 |
| TOOL_CALL | file_write 준비 중 · 8,200자 |

- 웹은 지금도 `detail`을 표시합니다(`생각 중: 답변 작성 중 · 1,234자`). 변경 없음.
- CLI의 `ui.status(state, detail)`는 지금 `detail`을 무시합니다 → 웹과 같이 `라벨: detail`로 표시합니다. 예전 CLI는 "생각 중…"만 보입니다(호환).

**MCP `get_task`**: 상태가 `running`·`waiting_approval`일 때만 `progress`를 넣습니다.

```json
"progress": {
  "phase": "tool_call",
  "tool": "file_write",
  "output_chars": 8200,
  "model_calls": 3,
  "updated_at": "2026-10-14T22:45:44+09:00"
}
```

| `phase` | 의미 |
|---|---|
| `waiting_model` | 다른 요청이 모델을 쓰는 중 |
| `prompt` | 입력 처리 중 (첫 청크 전) |
| `reasoning` / `text` / `tool_call` | 생성 중 (`tool_call`이면 `tool`에 도구 이름) |
| `tool_running` | 도구·워커 실행 중 (`observe`가 도구 호출이 있는 ASSISTANT 메시지를 받을 때) |

- `McpTask`에 진행 필드를 두고 `changed()`로 저장합니다(5초 제한). 기다리는 `run_task`·`get_task`는 상태 조건으로만 깨어나므로 영향이 없습니다.
- MCP 서버 `instructions`와 `get_task` 설명에 추가: "running이 오래 계속되면 `progress.updated_at`이 갱신되는지로 진행 여부를 판단하세요. 갱신되고 있으면 기다리고, 몇 분 넘게 그대로면 `cancel_task`를 고려하세요."

### 4.8 관측 로그

모델 호출이 끝날 때마다(성공·실패 모두) INFO 1줄을 남깁니다. `idle-timeout`·`max-output-tokens`를 조정하는 근거가 되고, 지금처럼 마지막 실패가 로그에 남지 않는 문제도 없어집니다.

```
model call: model=local attempt=3 wait_ms=0 first_chunk_ms=5432 duration_ms=125310 chars=9800 finish=tool_calls tool=file_write prompt_tokens=3888 output_tokens=2650
```

토큰 수는 llama-server가 `usage`를 보낼 때만 넣습니다.

### 4.9 (선택, S5) 답변 실시간 표시

S4 뒤 진행 여부를 결정합니다(10장). 진행한다면:

- **협상**: `session.start`의 `client.features`에 `"chat.delta"`가 있을 때만 보냅니다. `protocol`은 2 그대로입니다(예전 CLI는 `features`를 보내지 않으므로 받지 않음). 웹 클라이언트도 `client: {type: "web", features: [...]}`를 보냅니다.
- **메시지**: `{"type": "chat.delta", "draft_id": 7, "text": "새로 추가된 글자"}`. 100ms마다 모아 보내고, 생각과 도구 인자는 보내지 않습니다.
- **임시 답변 규칙**: 클라이언트는 임시 답변을 하나만 둡니다. `draft_id`가 바뀌면(다음 모델 호출·재시도) 비우고 새로 시작하고, `chat.reply`나 `error`를 받으면 지우고 최종 결과를 표시합니다. 되묻기(`ChangeClaimDetector`, 출력 한도)로 버려진 답변도 이렇게 사라집니다.
- **도구 호출 문법 거르기**: `ToolCallMarkup`의 여는 표시(`<|tool_call>`, `<|tool_response>`, `<tool_call>`)부터 닫는 표시까지는 보내지 않습니다. 청크 끝이 여는 표시의 앞부분일 수 있으면 그 부분은 다음 청크까지 보류합니다.

---

## 5. 설정·배포 변경

```yaml
agent:
  models:
    - name: local
      # ... 기존 항목
      stream: ${LLAMA_STREAM:false}                    # true: 스트리밍 어댑터. S4에서 기본값을 true로
      max-output-tokens: ${LLAMA_MAX_OUTPUT_TOKENS:8192}
  model-call:
    max-retries: 2
    backoff: 1s
    read-timeout: ${MODEL_READ_TIMEOUT:300s}           # stream: false일 때 응답 전체를 기다리는 시간
    idle-timeout: ${MODEL_IDLE_TIMEOUT:180s}           # stream: true일 때 청크 사이 최대 간격 (첫 청크 전 포함)
    max-concurrent: ${MODEL_MAX_CONCURRENT:1}          # 동시에 보내는 모델 호출 수. llama-server --parallel과 같게
```

- 시작 시 검증(`AgentProperties`): `max-output-tokens`는 256 이상, `context-size × (1 − history.budget-ratio)` 이하(32k·0.6이면 13,107). `idle-timeout` > 0, `max-concurrent` ≥ 1.
- `.env.example`에 위 환경 변수 4개를 설명과 함께 추가합니다.
- `docker-compose.yml`의 llama 이미지(`server-cuda`, 계속 바뀌는 태그)를 S0에서 확인한 빌드의 태그로 고정합니다. 스트리밍 도구 호출 형식은 llama.cpp 빌드에 따라 달라질 수 있습니다.
- **S4 전까지 임시 운영**: 서버 `.env`의 `MODEL_READ_TIMEOUT`을 늘릴 수 있습니다(예: `600s` ≈ 13,000토큰). 웹·CLI는 요청 제한 10분, MCP는 작업 제한 30분이 상한이고, 늘릴수록 멈춘 서버를 늦게 알아챕니다.

---

## 6. 구현 순서와 완료 기준

| Phase | 구현 내용 | 완료 기준 |
|---|---|---|
| S0. 확인 | 8장 항목을 운영 서버의 llama-server로 확인. SSE 응답을 녹화해 `app/src/test/resources/llama-sse/`에 저장(답변만, 도구 1·2개, 긴 `file_write`, 생각 포함, `length`, 컨텍스트 초과) | 결과를 `IMPLEMENTATION_NOTES.md`에 기록. 스트리밍과 비스트리밍의 도구 호출 결과가 다르면 S4 보류 |
| S1. 스트리밍 어댑터 | `ModelCallListener`·`ModelProgress`·`ModelOutputLimitException`, `OpenAiCompat`(공통 코드 이동), `OpenAiStreamingModelStrategy`, 설정·검증, 두 어댑터의 `max_tokens` | R1~R12 통과, 기존 테스트 전부 통과 |
| S2. 라우터·루프 | 세마포어, 출력 한도 되묻기, `MODEL_TIMEOUT`·`MODEL_OUTPUT_LIMIT`, `ErrorCode.messageOf`, 리스너 연결, 관측 로그 | L1~L8 통과 |
| S3. 진행 표시 | `ProgressThrottle`, 웹·CLI `detail`, CLI 표시, `RunObserver`, MCP `progress`, MCP 안내 문구 | P1~P5 통과 (CLI는 세 OS CI) |
| S4. 운영 전환 | `production` 배포 → 서버 `.env`에 `LLAMA_STREAM=true` → 수용 시나리오 → 기본값을 `true`로 변경, llama 이미지 태그 고정 | A1~A6 확인, 실측(첫 청크까지 시간, 생성 속도)을 노트에 기록 |
| S5. (선택) 답변 실시간 표시 | 4.9 | D1~D5 통과 |
| S6. 정리 | 1~2주 문제가 없으면 `SpringAiOpenAiModelStrategy`와 `stream`·`read-timeout` 설정을 없앨지 결정 | — |

---

## 7. 테스트

### 7.1 스트리밍 어댑터 (가짜 llama-server)

JDK `HttpServer`로 S0에서 녹화한 SSE를 재생합니다. 청크 사이 지연과 중간 멈춤·끊김을 지정할 수 있게 하고, 테스트에서는 `idle-timeout`을 300ms로 둡니다.

| ID | 시나리오 | 기대 결과 |
|---|---|---|
| R1 | 답변만 | 텍스트 응답. 진행 알림 PROMPT → TEXT, 글자 수 증가 |
| R2 | 도구 1개, 인자가 여러 청크로 나뉨 | 도구 호출 1개, 인자 원문 일치 |
| R3 | 도구 2개 (index 0·1) | 순서·인자 정확 |
| R4 | 생각 델타 포함 | 답변에 생각 없음, REASONING 진행 알림 |
| R5 | content에 도구 호출 문법 (서버가 파싱 못 함) | 지금처럼 제거 |
| R6 | `finish_reason=length` | `ModelOutputLimitException` |
| R7 | 첫 청크 전에 멈춤 | idle 시간쯤 뒤 `ModelTimeoutException`, 메시지에 "첫 응답 전" |
| R8 | 생성 도중 멈춤 | `ModelTimeoutException`, 메시지에 단계·받은 글자 수 |
| R9 | **긴 스트림**: 전체 시간은 idle의 10배, 청크 간격은 idle보다 짧음 | 성공 (이번 장애의 회귀 테스트) |
| R10 | 연결 거부 / HTTP 500 / HTTP 400 컨텍스트 초과 / SSE `error` 이벤트 / `finish_reason` 없이 종료 | 4.4 표대로 변환 |
| R11 | 스트리밍 중 호출 스레드 인터럽트 | 1초 안에 `AgentException(REQUEST_TIMEOUT)`, 가짜 서버가 연결 종료를 감지 |
| R12 | 요청 본문 | `stream`, `stream_options`를 빼면 같은 이력·도구로 기존 어댑터가 보내는 본문과 같음 |

### 7.2 라우터·루프 (`FakeModelStrategy`)

| ID | 시나리오 | 기대 결과 |
|---|---|---|
| L1 | `max-concurrent=1`에서 두 호출을 동시에 | 두 번째는 첫 번째가 끝난 뒤 시작, WAITING 진행 알림 |
| L2 | 허가를 기다리는 중 인터럽트 | `REQUEST_TIMEOUT`, 남은 허가 수 그대로 |
| L3 | 재시도 백오프 중 | 허가를 반납한 상태 (다른 호출이 진행됨) |
| L4 | `ModelTimeoutException` | 재시도 없음, `MODEL_TIMEOUT` |
| L5 | 출력 한도 1회 | 되묻기 메시지를 넣고 계속, 잘린 응답은 저장·실행 안 됨 |
| L6 | 출력 한도 2회 | `MODEL_OUTPUT_LIMIT` |
| L7 | 오류 메시지 | 웹 `error.message`와 MCP `error.message`에 예외 메시지(4.6). `INTERNAL_ERROR`는 기본 문구 |
| L8 | 관측 로그 | 성공·실패 모두 1줄, 4.8 필드 |

### 7.3 진행 표시

| ID | 시나리오 | 기대 결과 |
|---|---|---|
| P1 | 진행 알림이 연속으로 발생 | 웹·CLI로는 1초에 1번 이하, 단계·도구가 바뀌면 바로 |
| P2 | 단계별 문구 | 4.7 표와 같음 |
| P3 | MCP 실행 중 `get_task` | `progress`(phase·tool·output_chars·model_calls·updated_at). 끝나면 없음 |
| P4 | MCP 진행 저장 빈도 | 단계 변경을 빼면 Redis 저장이 5초에 1번 이하 |
| P5 | CLI가 `detail` 있는 `agent.status`를 받음 | `라벨: detail` 표시 (`node --test`) |

### 7.4 수용 (운영 서버, S4)

| ID | 시나리오 | 기대 결과 |
|---|---|---|
| A1 | **이번 장애 재현**: Claude Code에서 MCP로 "약 1만 자 파일 작성" | 완료 (지금은 120초에서 `MODEL_UNAVAILABLE`) |
| A2 | A1 진행 중 `get_task` | `progress.updated_at`과 `output_chars`가 계속 갱신 |
| A3 | 웹 요청을 처리하는 중 MCP 작업 시작 | MCP는 `waiting_model` 표시 후 정상 처리 |
| A4 | llama 컨테이너를 멈춘 상태에서 요청 | 몇 초 안에 `MODEL_UNAVAILABLE`, 재시작 후 정상 |
| A5 | 긴 생성 중 웹에서 취소 | llama 로그에 `cancel task`, 다음 요청이 바로 처리됨 |
| A6 | `LLAMA_STREAM=false`로 재시작 | 기존 방식으로 동작 |

### 7.5 (S5) 답변 실시간 표시

| ID | 시나리오 | 기대 결과 |
|---|---|---|
| D1 | `features`에 `chat.delta`가 없음 | `chat.delta`를 보내지 않음 |
| D2 | 도구 호출 문법이 청크 경계에 걸침 | 문법 부분은 보내지 않음 |
| D3 | 재시도·다음 단계 | 새 `draft_id` |
| D4 | 되묻기로 버려진 답변 | 최종 `chat.reply`만 남음 (웹 수동 확인) |
| D5 | 100ms 묶음 | 초당 10번 이하 |

---

## 8. 구현 전 확인할 것 (S0)

운영 서버에서 llama-server에 직접 요청해 확인합니다(`curl -N`으로 `"stream": true` 요청).

- **스트리밍 도구 호출 형식 (가장 중요)**: Gemma 4 템플릿에서 `tool_calls` 델타의 `index`·`id`·`name`·`arguments`가 어떻게 오는지. 같은 요청을 `stream: true/false`로 보내 도구 호출 결과가 같은지. 다르면 S4를 보류합니다.
- **첫 청크 전 동작**: 응답 헤더를 언제 보내는지, 이 빌드에 프롬프트 처리 진행을 청크로 보내는 옵션(`return_progress` 등)이 있는지. 있으면 `idle-timeout`을 줄일 수 있지만, 이 설계는 없어도 동작합니다.
- **최대 입력의 첫 청크 시간**: 입력이 예산 최대(약 19.6k토큰)일 때 첫 청크까지 걸리는 시간. `idle-timeout` 180초가 충분한지 판단합니다.
- `max_tokens`를 넘으면 `finish_reason: "length"`가 오는지.
- `stream_options.include_usage` 지원 여부 (없으면 로그에서 토큰 수를 뺌).
- 스트리밍 중 컨텍스트 초과가 HTTP 400으로 오는지, SSE `error` 이벤트로 오는지.
- 클라이언트가 연결을 닫으면 생성이 바로 멈추는지 (`srv stop: cancel task`).
- 가상 스레드를 인터럽트하면 스트림 읽기가 바로 끝나는지 (JDK 21: 소켓 읽기 중인 가상 스레드를 인터럽트하면 소켓이 닫힘).
- `ChatCompletionAccumulator`가 녹화한 청크를 처리하는지 (사용량만 있는 마지막 청크, 반복되는 도구 호출 id 등).
- `SpringAiOpenAiHttpClient` + `ClientOptions` + `OpenAIClientImpl` 조합에서 `read`와 `request`가 분리되어 적용되는지. 요청 헤더로 확인할 수 있습니다: `X-Stainless-Read-Timeout`은 idle 초, `X-Stainless-Timeout`은 없어야 함.

---

## 9. 위험과 대응

| 위험 | 대응 |
|---|---|
| 스트리밍 모드의 도구 호출 파싱이 비스트리밍과 다름 (llama.cpp 빌드·템플릿에 따라) | S0에서 비교, R1~R5를 녹화본으로 고정, `LLAMA_STREAM=false`로 즉시 되돌림 |
| llama 이미지가 계속 바뀌는 태그라 이미지 갱신 때 동작이 바뀜 | S0에서 확인한 태그로 고정 (5장) |
| 슬롯이 하나라 동시 요청은 순서대로 처리되어 대기가 길어짐 | 대기는 시간 초과로 세지 않고 표시만 함. `--parallel 2`는 슬롯당 컨텍스트가 줄어 별도 검토 |
| 되묻기 후에도 모델이 같은 큰 출력을 시도 | 두 번째에 `MODEL_OUTPUT_LIMIT`로 끝남. 자주 일어나면 시스템 프롬프트에 "큰 파일은 나눠 작성" 규칙 추가를 검토 |
| 웹·CLI 요청 제한 10분: 한도에 가까운 출력이 여러 번 필요한 작업은 여전히 넘을 수 있음 | 긴 작업은 MCP(30분). `request-timeout` 조정은 별도로 결정 |
| Spring AI·openai-java 업그레이드 때 `SpringAiOpenAiHttpClient`·`ClientOptions` API가 바뀜 | 이 API는 `OpenAiStreamingModelStrategy` 생성자 한 곳에서만 쓰고, R7·R9·R11로 동작 변화를 감지 |
| 진행 알림이 잦아 WebSocket·Redis 부하 | 1초·5초 제한 |

---

## 10. 결정이 필요한 사항 (지시가 없으면 기본값으로 진행)

| 항목 | 기본값 | 대안 |
|---|---|---|
| 구현 방식 | openai-java 직접 사용, 기존 어댑터는 대체 경로로 유지 | Spring AI `stream()` (2.2의 이유로 이번 문제를 해결하지 못함) |
| `idle-timeout` | 180초 | 더 짧게 (프롬프트 처리 중에도 청크를 받을 수 있으면 60초) |
| 출력 한도 | 8,192토큰 (약 6분) | 4,096 / 12,288 (최대 13,107) |
| 출력 한도 초과 | 1회 되묻기 후 오류 | 바로 오류 |
| 동시 모델 호출 | 1 (앱 안 대기열) | llama `--parallel 2`와 함께 2 |
| 답변 실시간 표시(S5) | 하지 않음 (진행 표시까지) | S4 뒤 진행 |
| 기존 어댑터 | S4 뒤 1~2주 유지 후 제거 결정 | 계속 유지 |
