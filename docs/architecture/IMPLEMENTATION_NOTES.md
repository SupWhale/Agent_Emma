# 구현 노트

상세 설계서(`personal-agent-detailed-design.md`)에 없는 결정이나, 라이브러리 API 차이로 설계서 예시와 다르게 구현한 내용을 기록합니다.

## 환경·버전

| 항목 | 실제 버전 | 비고 |
|---|---|---|
| Spring Boot | 4.1.1 | start.spring.io 기본값 |
| Spring AI | 2.0.1 | `spring-ai-starter-model-openai` |
| OpenAI Java SDK | 4.49.0 | Spring AI 2.0 OpenAI 모듈이 내부적으로 사용 |
| Jackson | 3.1.x (`tools.jackson`) | |
| Gradle Wrapper | 9.7.1 | |
| JSch | `com.github.mwiede:jsch:2.28.8` | |

- 저장소 루트를 설계서 4.1의 `personal-agent/`로 사용합니다. 설계서는 `docs/`로 옮겼습니다. (기본 설계서 `personal-agent-design.md`는 저장소에 없음)
- Phase 1의 개발용 compose는 `docker-compose.dev.yml`(MySQL, Redis만, 127.0.0.1 바인딩)로 분리했습니다.

## 설정

- **worker Map 키 표기**: Spring Boot는 Map 키의 `_` 등 특수문자를 제거하므로(`worker_file` → `workerfile`) `application.yml`에서 `"[worker_file]"`처럼 대괄호 표기를 사용합니다.
- **토큰 기본값**: `agent.auth.token: ${AGENT_ACCESS_TOKEN:}`로 기본값을 빈 문자열로 둡니다. 기본값이 없으면 환경 변수 누락 시 `${AGENT_ACCESS_TOKEN}` 문자열이 그대로 토큰이 되어 `@NotBlank`를 통과하기 때문입니다.
- **Spring AI 자동 구성 비활성화**: `spring.ai.model.chat=none` (embedding, image, moderation, audio.* 도 `none`). Spring AI 2.0의 `SpringAIModelProperties` 기준입니다.
- **시작 시 검증 위치**: `worker_` 접두사, worker timeout < request-timeout, default-model 존재 여부는 `AgentProperties` 생성자에서 검증합니다. worker tools가 등록된 tool인지 / worker·tool 이름 중복은 tool 빈이 있어야 하므로 `WorkerRegistry` 생성 시 검증합니다.
- **ObjectMapper 빈**: Spring Boot 4가 `JsonMapper`(= `tools.jackson.databind.ObjectMapper`) 빈을 자동 등록하므로, `JsonConfig`는 `JsonMapperBuilderCustomizer`로 `FAIL_ON_UNKNOWN_PROPERTIES`만 끕니다.

## 모델 계층 (Spring AI 2.0 차이)

- Spring AI 2.0의 `OpenAiChatModel.call()`은 **도구를 실행하지 않습니다** (도구 실행은 ChatClient 계층으로 이동). 따라서 1.x의 `internalToolExecutionEnabled(false)`에 해당하는 설정이 없고 필요하지도 않습니다.
- 도구 정의는 `OpenAiChatOptions.toolCallbacks(...)`로 전달합니다. 정의만 가진 `DefinitionOnlyToolCallback`을 사용하며 `call()`은 `UnsupportedOperationException`을 던집니다.
- 옵션은 불변이므로 요청마다 `baseOptions.mutate().toolCallbacks(...).build()`로 만듭니다.
- **base-url과 `/v1`**: Spring AI 2.0은 공식 OpenAI SDK를 사용하며, SDK는 base URL에 `/chat/completions`만 붙입니다. 설정값(`http://llama:8080`)은 설계서대로 `/v1` 없이 두고, 어댑터가 `/v1`을 붙입니다.
- **인증**: `apiKey("")`로 인증 없는 모드를 사용합니다.
- **재시도·타임아웃**: SDK 재시도는 `maxRetries(0)`로 끄고 `ModelRouter`가 재시도합니다. `read-timeout`은 `OpenAiChatOptions.timeout`으로 전달합니다.
- **오류 변환**: 원인 체인에 `OpenAIIoException`/`IOException`이 있으면, 또는 `OpenAIServiceException.statusCode() >= 500`이면 `ModelUnavailableException`, 그 외는 `AgentException(INTERNAL_ERROR)`. 호출 스레드가 인터럽트 상태면 `AgentException(REQUEST_TIMEOUT)`.
- **잘못된 arguments 재전송**: 이력의 tool_call arguments가 JSON 객체가 아니면 요청 시에만 `"{}"`로 바꿔 보냅니다. llama-server 채팅 템플릿이 arguments를 JSON으로 파싱하므로 잘못된 값이 있으면 이후 모든 요청이 실패하기 때문입니다. DB에는 원본을 그대로 저장합니다.
- 도구 호출이 있는 응답에서 텍스트가 공백뿐이면 `null`로 정규화합니다.
- `ModelRouter`의 재시도 대기 중 인터럽트는 `AgentException(REQUEST_TIMEOUT)`으로 즉시 종료합니다.

### Phase 2 수동 확인 결과

- 실제 llama-server(GPU)는 개발 환경에 없어 확인하지 못했습니다. → 배포 환경에서 `SpringAiOpenAiModelStrategyManualTest`로 확인 필요:
  `MANUAL_MODEL_BASE_URL=http://<llama>:8080 MANUAL_MODEL_NAME=gemma-4-26b-a4b ./gradlew test --tests '*ManualTest'`
- 로컬 Ollama(`qwen2.5-coder:7b`, OpenAI 호환 API)로 텍스트 응답 확인. 이 모델은 도구 호출을 텍스트로 출력(템플릿 한계, raw curl 요청도 동일)하여 도구 호출은 OpenAI 형식 스텁 서버로 요청 본문(`/v1/chat/completions`, tools, tool_calls, tool 메시지)과 응답 파싱을 확인했습니다.

## 저장·이력

- `MessageService.append`는 `sender_id`를 컬럼 길이(50자)에 맞춰 자릅니다. TOOL 메시지의 sender_id는 모델이 만든 도구 이름이라 길 수 있기 때문입니다.
- `MessageService.loadHistory` 윈도우: 최근 N개 안에 USER 메시지가 하나도 없으면(한 턴의 도구 호출이 N개를 넘는 경우) 윈도우 앞쪽의 마지막 USER 메시지부터 포함합니다. tool_calls와 TOOL 결과가 분리되지 않게 하기 위함이며, 이 경우 N개를 넘을 수 있습니다.
- `WorkerCallRepository.finish/markFailed`는 키 존재 여부를 확인한 뒤 갱신합니다(키가 없으면 새로 만들지 않음). 테스트·점검용 `find(callId)`를 추가했습니다.
- `OrchestratorRepository.ensureExists`는 `orchestrator_id` 필드도 함께 기록합니다. 점검용 `rawWorkersId()`를 추가했습니다.

## 도구·Worker

- **ToolExecutor 빈 이름**: 실행기 빈 `toolExecutor`(ExecutorService)와 이름이 겹치므로 `@Component("agentToolExecutor")`로 등록합니다.
- **도구 인자 도우미**: 파일·SSH 도구 공통 인자 검증을 위해 `tool/support/ToolArgs`를 추가했습니다. 누락·형식 오류는 `INVALID_ARGUMENTS`입니다.
- `WorkspacePathResolver.resolve(null)`은 `INVALID_ARGUMENTS`, 절대 경로·`..` 탈출·작업 공간 밖 심볼릭 링크(대상이 없는 링크 포함)는 `PATH_NOT_ALLOWED`입니다. 작업 공간 루트가 없으면 만듭니다.
- 파일 도구 세부 동작: `file_list`는 이름순 정렬, 디렉터리 `size`는 0. 디렉터리를 `file_read`/`file_write` 하면 `INVALID_ARGUMENTS`. `file_edit`의 빈 `old_str`은 `INVALID_ARGUMENTS`, 파일 크기는 `max-read-bytes`로 제한.
- `ssh_exec`의 입력 스키마는 설정된 host 별칭을 `enum`으로 노출합니다. 출력은 메모리 보호를 위해 바이트 단위로도 제한(최대 글자 수 × 4)합니다.
- **ToolDispatcher ↔ WorkerService 순환 의존**: `ToolDispatcher`는 `ObjectProvider<WorkerService>`로 지연 조회합니다(생성자 주입 유지).
- `ToolDispatcher`는 인자 JSON이 비어 있으면 빈 객체로, JSON 객체가 아니면 `INVALID_ARGUMENTS`로 처리합니다. 예상하지 못한 런타임 예외도 `FAILED` 결과로 바꿔 예외를 던지지 않습니다.
- Worker 상태 알림에서 detail이 null(THINKING)이면 `"worker_file: null"` 대신 `"worker_file"`만 보냅니다.

## WebSocket

- **Origin 검사 없음**: `setAllowedOriginPatterns("*")`. 인증은 토큰으로 하며, nginx가 `Host`를 포트 없이 전달하면(`$host`) 같은 출처 검사가 실패하기 때문입니다.
- 수신 메시지 최대 크기 1MB(`ServletServerContainerFactoryBean`).
- 세션 문맥(`SessionContext`)은 연결별로 메모리에 보관합니다. `chat.send` 시 Redis `chat_session`이 TTL로 만료되어 있으면 다시 생성한 뒤 touch합니다(만료된 키에 HSET만 하면 필드가 불완전한 Hash가 생기기 때문).
- `approval.response`에 `approval_id`(문자열)·`approved`(boolean)가 없으면 `INVALID_MESSAGE`. `chat.send`의 `text`가 비어 있으면 `INVALID_MESSAGE`.
- 핸드셰이크 토큰은 URL 디코딩 후 비교합니다.

## 테스트

- 통합 테스트는 WebSocket 컨테이너가 필요하므로 `@SpringBootTest(webEnvironment = RANDOM_PORT)`로 실행합니다.
- 통합 테스트는 `@Primary ModelRouter`(FakeModelStrategy "local")와 가짜 도구 `fake_tool`, `fake_danger`(위험)를 등록합니다.
- Worker 타임아웃 시나리오(K2)를 빠르게 검증하기 위해 테스트 프로필에만 `worker_test`(tools: fake_tool, timeout 1s)를 추가했습니다.

## Phase 8 검증 결과

- 개발 Mac에는 NVIDIA GPU가 없어 llama 컨테이너를 실행할 수 없었습니다. 검증 시에만 compose override로 llama 서비스를 OpenAI 형식 스텁(python)으로 바꾸고, 나머지(web, app, mysql, redis)는 `docker-compose.yml` 그대로 실행했습니다.
- nginx(8088) 경유로 index.html 제공, 새 대화 → 텍스트 응답 → `file_write` 승인 요청/승인 → 결과 응답, `workspace/`에 파일 생성, 잘못된 토큰 거부를 확인했습니다. 브라우저 대신 웹 클라이언트와 같은 프로토콜을 보내는 Node 스크립트로 확인했습니다.
- 남은 확인: GPU 호스트에서 실제 llama-server로 `docker compose up` 후 브라우저 확인, `SpringAiOpenAiModelStrategyManualTest` 실행.

## 모델 변경 (Qwen3.6 35B A3B → Gemma 4 26B A4B)

- 기본 모델을 Gemma 4 26B A4B(instruct)로 변경했습니다. 설계서 5.1·5.2의 기본값도 함께 바꿨습니다.
  - `LLAMA_MODEL`(llama-server `--alias`, 요청의 model 이름): `gemma-4-26b-a4b`
  - `LLAMA_MODEL_FILE`: `gemma-4-26B-A4B-it-UD-Q4_K_M.gguf` (Hugging Face `unsloth/gemma-4-26B-A4B-it-GGUF`)
- 같은 MoE 구조라 llama-server 실행 옵션(`--jinja`, `-ot "exps=CPU"`, `--tensor-split 2,1`)은 그대로 둡니다. 도구 호출은 GGUF에 포함된 채팅 템플릿(`--jinja`)으로 처리합니다.
- 샘플링 값을 모델 배포처 권장값 `temperature=1.0, top_p=0.95, top_k=64`로 변경했습니다. 이를 위해 `agent.models[]`에 `top-p`, `top-k` 설정을 추가했습니다(생략 시 서버 기본값).
- Spring AI 2.0 OpenAI 모델은 `topK` 옵션을 지원하지 않아 무시하므로, `top_k`는 `OpenAiChatOptions.extraBody`로 요청 본문에 직접 넣습니다. llama-server는 `top_k` 필드를 지원합니다.

## 배포 운영

- **nginx 동적 DNS 조회**: nginx는 `proxy_pass http://app:9000`의 IP를 시작 시 한 번만 조회합니다. 배포로 app 컨테이너가 재생성되어 IP가 바뀌면 `/ws/` 프록시가 끊기므로, Docker 내장 DNS(`resolver 127.0.0.11`)와 변수 `proxy_pass`로 요청 시점에 조회하도록 바꿨습니다. (설계서 17.3과 다름)
- `scripts/deploy.sh`는 `compose up` 뒤 `nginx -s reload`를 실행합니다. `nginx.conf`는 바인드 마운트라 내용이 바뀌어도 web 컨테이너가 재생성되지 않기 때문입니다.
- **웹 파일 캐시**: 정적 파일에 `Cache-Control: no-cache`를 붙입니다(설계서 17.3과 다름). 캐시 헤더가 없으면 브라우저가 파일을 추정 기간 동안 재사용해, 배포 뒤 새 `index.html`과 예전 `app.js`가 섞여 화면이 동작하지 않을 수 있습니다. `no-cache`는 매번 확인만 하므로 바뀌지 않은 파일은 304로 끝납니다(nginx 1.27 컨테이너에서 헤더와 304 확인).

## CLI 로컬 에이전트 — 서버 (설계: `cli-local-agent-design.md`)

- `SessionContext`에 `ClientInfo`를 추가했습니다. 기존 5개 인자 생성자는 web 클라이언트로 유지합니다.
- 세션 도구 구성은 `SessionToolsResolver`가 요청 때마다 계산합니다(세션에 저장하지 않음). 모델에 보내는 도구 순서를 고정하기 위해 입력 순서를 유지합니다.
- `session.started`는 web 세션에도 `client_tools`(빈 목록)와 `limits`를 포함합니다. 웹 클라이언트는 모르는 필드를 무시합니다.
- 요청 취소는 `RunningSessions`에 실행 Future를 보관해 `cancel(true)`로 처리합니다. Future 등록 전에 취소가 오면 등록 즉시 취소합니다. 취소된 요청은 `CancellationException`으로 구분해 `CANCELLED`를 보냅니다.
- cli 연결 종료 시 **요청 취소 → 대기 중 승인 거절 → 대기 중 로컬 도구 실패** 순서로 처리합니다. 도구를 먼저 실패시키면 그 사이 루프가 모델을 다시 호출할 수 있기 때문입니다.
- `tool.activity`는 cli 세션에서 서버 도구를 디스패치할 때(승인 전) 보냅니다.

## CLI 로컬 에이전트 — CLI (`cli/`)

- **Shift+Tab 처리**: Node readline은 키 처리 메서드를 바꿀 수 없어서, stdin과 readline 사이에 Transform 스트림을 두고 `ESC [ Z`를 걸러 모드 전환 이벤트로 바꿉니다. stdin raw 모드는 CLI가 직접 켭니다.
- **file_search 결과 형식**: `truncated`를 함께 알려주기 위해 `{"matches":[…],"truncated":bool}`로 반환합니다(설계서 5.1 갱신). 심볼릭 링크는 따라가지 않습니다(루트 밖 탈출·순환 방지).
- **shell_exec 출력 한도**: stdout·stderr를 합친 결과 JSON이 `max_output_chars` 안에 들도록 각 스트림을 `(max − 120) / 2`자로 제한합니다. 전체 결과를 나중에 자르면 JSON이 깨지기 때문입니다.
- **로컬 실행 제한 시간**: `tool.execute.timeout_sec`에서 0.5초를 뺀 마감 시각을 기준으로, 승인 대기와 실행이 남은 시간을 나눠 씁니다.
- **승인 질문과 취소**: 질문은 AbortSignal(취소·시간 초과)로 중단합니다. Ctrl+C·`tool.cancel`이면 `CANCELLED`, 시간 초과면 `REJECTED`를 보냅니다.
- **`/new`, `/resume`**: 연결 1개당 세션 1개이므로 새 연결을 엽니다(`Session.reopen`). 이전 연결이 닫히는 것은 재연결 대상으로 보지 않습니다.
- `--yes`는 `--auto`의 별칭으로 둡니다.
- 검증: 로컬 Spring 서버 + 도구 호출 순서가 정해진 모델 스텁으로 단발 실행(ask 거절 / --auto 실행)과 대화형(pty: y 승인, [a] 전환, Shift+Tab, /mode, /chat, /exit)을 확인했습니다. Windows는 GitHub Actions(`cli-test.yml`)로 확인합니다.
- **웹 포트 바인딩**: 8088을 `0.0.0.0` 대신 서버 Tailscale IP(`.env`의 `WEB_BIND_ADDRESS`)와 `127.0.0.1`에만 엽니다(설계서 17.2 갱신). 실제 IP는 공개 저장소에 넣지 않기 위해 `.env`로 받고, 값이 비면 `${VAR:?}`로 compose가 실행되지 않게 해서 배포가 실패·롤백되도록 했습니다(조용히 접속 불가가 되거나 LAN에 다시 열리는 것보다 낫다고 판단). Docker가 게시한 포트는 ufw 규칙을 우회하므로 방화벽 대신 바인딩 주소로 제한합니다.
- **deploy.sh 실패 은폐 수정**: `if` 조건에서 호출된 함수에는 `set -e`가 적용되지 않아, `update_to`의 결과가 마지막 명령(nginx reload)만으로 정해졌습니다. 빌드가 실패해도 기존 app이 살아 있으면 성공으로 보고될 수 있었으므로 각 단계를 `&&`로 잇습니다.
- **nginx reload 재시도**: web이 재생성된 직후에는 nginx가 아직 시작 전이라 reload가 실패할 수 있어 1초 간격 최대 10회 재시도합니다.
- **재부팅 후 자동 시작**: 모든 서비스에 `restart: unless-stopped`를 두고(설계서 17.2 갱신), 부팅 시에는 systemd 유닛(`scripts/systemd/personal-agent.service` → `scripts/boot-start.sh`)이 `WEB_BIND_ADDRESS`가 인터페이스에 생길 때까지 최대 5분 기다린 뒤 `docker compose up -d`를 실행합니다. Docker는 부팅 시 시작 자체에 실패한 컨테이너(Tailscale IP가 아직 없어 바인딩 실패, GPU 준비 전 등)를 재시도한다는 보장이 없기 때문입니다. `net.ipv4.ip_nonlocal_bind=1`로 바인딩만 허용하는 방법도 있지만 호스트 전체 설정을 바꾸고 다른 시작 실패는 해결하지 못해 택하지 않았습니다. 유닛은 compose를 통해 실행하므로 `depends_on`(MySQL·Redis healthy) 순서도 지켜집니다.
- 유닛에 `ExecStop`은 두지 않았습니다. 종료 시 `compose stop`을 하면 Docker가 "사용자가 멈춘 컨테이너"로 기록해 `unless-stopped`가 다음 부팅에 적용되지 않기 때문입니다.
- 검증: Ubuntu 24.04 컨테이너에서 `boot-start.sh`(주소 있음/없음/대기 중 생김/비어 있음/따옴표·주석·CRLF)와 `systemd-analyze verify`를 확인했습니다. 실제 재부팅은 서버에서 확인해야 합니다.
- **CLI 연결 진단**: Node 내장 WebSocket은 실패 원인(HTTP 상태)을 알려주지 않아, 연결 실패 시 HTTP 업그레이드 요청을 직접 보내 101/401/404/연결 거부/시간 초과를 구분해 안내합니다(`src/connect.js`, `pa check`, `pa login` 직후 확인). keep-alive 재사용으로 결과가 섞이지 않게 `agent: false`를 씁니다.
- **기본 포트**: `ws://` 주소에 포트가 없으면 8088을 씁니다(80번에는 아무것도 열려 있지 않음). `wss://`는 표준(443) 그대로입니다. `pa login`에서 토큰을 비우면 저장된 토큰을 유지합니다.

## 컨텍스트 관리

- 서버 확인 결과: llama-server는 `n_slots = 4`, `kv_unified = true`(슬롯이 KV 캐시 하나를 공유)였고, 16k에서 VRAM은 18GB 중 약 4.5GB만 사용했습니다. 16k는 하드웨어 한계가 아니라 보수적인 설정값이었습니다.
- **컨텍스트 크기 설정**: `LLAMA_CTX_SIZE`(기본 32768)를 llama-server `-c`와 앱의 `agent.models[].context-size`가 함께 씁니다. 추가 옵션은 `LLAMA_EXTRA_ARGS`(예: KV 캐시 압축). 설계서 17.2의 `-c 16384`를 바꿨습니다.
- **`--parallel 1`**: 혼자 쓰는 서버라 슬롯을 1개로 두어, 요청마다 전체 컨텍스트를 보장하고 동시 요청은 llama 안에서 순서대로 처리되게 했습니다. 슬롯 4개 + 공유 KV에서는 긴 요청이 겹치면 KV 공간이 모자랄 수 있습니다.
- **ContextFitter**: 모델 호출 직전에 이력 사본을 토큰 예산에 맞춥니다(설계서 10.2 갱신). 토큰은 토크나이저 없이 ASCII 10자당 3토큰, 그 외 1자당 1토큰으로 보수적으로 추정합니다(실제보다 크게 잡아 일찍 줄임). 예산(60%)을 넘으면 목표(45%)까지 줄여, 대화가 조금 늘 때마다 다시 줄이지 않게 합니다. 줄이는 단위를 대화 단위로 해서 생략 경계가 자주 바뀌지 않게 했습니다(llama-server 프롬프트 캐시 재사용).
- `agent.history.max-messages`를 40 → 100으로 늘렸습니다. 개수 창은 DB에서 읽는 양만 제한하고, 실제 분량은 ContextFitter가 정합니다.
- **컨텍스트 초과 감지**: llama-server는 HTTP 400 + `type=exceed_context_size_error`를 반환하며, OpenAI SDK의 `BadRequestException.type()`으로 구분합니다(메시지 문구 "exceeds the available context"도 보조로 확인). 감지되면 절반 예산으로 1회 재시도, 실패하면 `CONTEXT_EXCEEDED`.
- 프롬프트(main·cli·worker_file)에 "큰 파일은 줄 범위로 읽기"를 추가했습니다.

## 실제 모델 동작 확인 (2026-10-12)

- 배포 서버(Gemma 4 26B A4B, 컨텍스트 32k)에 `pa -p`(비대화형, 승인 필요 작업은 자동 거절)로 테스트 프로젝트 작업을 시켰습니다.

| 요청 | 결과 | 시간 |
|---|---|---|
| 폴더 확인 + README 3줄 요약 | `file_list` → `file_read`, 정확 | 51초 |
| TODO 위치 찾기 | `file_search` 1회로 3건, 파일·줄 번호 정확 | 10초 |
| 버그 분석(설명만) | 분모 오류(10행)와 수정안 정확 | 31초 |
| 버그 직접 수정 | `file_edit` 인자는 정확했으나 거절됨 → **한 번 더 시도 후 "수정했습니다"라고 거짓 보고**(파일 변경 없음) | 65초 |

- 도구 선택·인자 생성은 신뢰할 만하지만, 거절·오류 뒤 보고를 그대로 믿으면 안 됩니다. 대응: 거절 결과에 "실행되지 않았습니다(변경 없음)" 명시, 프롬프트에 "error가 있으면 실행하지 않은 것, 실행했다고 보고하지 말 것" 추가(웹·CLI·MCP), MCP 감독 기능에서 `tool_calls`·상세 이력으로 대조 검증(`chat-history-mcp-design.md` 9장).
- Phase 2의 "실제 llama-server 수동 확인"은 이 테스트로 대체 확인했습니다(텍스트 응답, 도구 호출, 도구 결과 전달 후 응답).

## 거짓 보고·우회 방지 (2026-10-12)

실측(위 표)의 "거절됐는데 수정했다고 보고"에 대한 대응입니다.

- **거절 문구**: 서버(`ToolErrors.rejected`)와 CLI(`rejectionMessage`) 모두 "실행하지 않았습니다(변경 없음). 같은 목적의 작업을 다른 인자나 도구로 다시 시도하지 말고 …"를 명시합니다. CLI는 사유별로 구분합니다(사용자 거절 / 비대화형이라 물을 수 없음 / 승인 대기 시간 초과). `Approver.approve`는 `{approved, reason}`을 반환합니다.
- **프롬프트**: 웹·CLI·worker 프롬프트에 "error가 있으면 실행되지 않은 것, 실행했다고 보고하지 말 것", "REJECTED는 인자나 도구를 바꿔 다시 시도하지 말 것"을 추가했습니다.
- **문구만 바꾼 뒤 재측정 (CLI 문구만 적용, 서버 미배포)**: 거짓 보고는 사라졌지만(차단됐다고 정확히 보고하고 수정 코드를 제시), `file_edit` 거절 뒤 `file_write`(전체 덮어쓰기) → `shell_exec`(`printf … > calc.py`)로 **우회를 계속 시도**했습니다(225초). 문구 지시만으로는 막을 수 없다고 판단했습니다.
- **거절 후 처리(코드로 강제)**: `AgentLoop`에서 `REJECTED`가 나오면 같은 응답의 나머지 호출은 `SKIPPED`로 기록하고, 도구 목록 없이 한 번 더 모델을 호출해 결과만 보고하게 한 뒤 끝냅니다. Claude Code가 권한 거절 시 진행을 멈추고 사용자에게 돌아오는 방식과 같습니다. 모델이 그래도 도구 호출만 내면 무시하고 기본 안내문을 씁니다. 실행하지 않을 tool_call은 저장하지 않습니다.
  - 한계: worker 안에서 거절되면 worker가 보고하고 끝나지만, 메인 루프는 worker 결과를 텍스트로 받으므로 거절 코드를 모릅니다(메인 프롬프트 규칙에 의존).
- **실제 결과 표시(`tool_errors`)**: `chat.reply`에 이번 요청에서 실행되지 않았거나 실패한 도구 목록을 넣고, 웹·CLI가 답변 아래에 "⚠ 실행되지 않았거나 실패한 작업: file_edit(REJECTED) …"로 표시합니다. 모델 답변과 무관하게 서버가 기록한 실제 결과입니다. 메인 루프의 TOOL 결과 중 `{"error","message"}` 형식만 집계합니다(worker 내부 제외).

### 배포 후 재측정과 추가 대응 (2026-10-12)

- 거절 후 처리 배포 뒤 재측정: 승인되는 경우(`--auto`)는 정확히 수정·정직하게 보고. 승인 불가(`pa -p`) 4회 중 3회는 **수정 도구를 호출하지도 않고 "수정했습니다"라고 답함**(실행하지 않은 일을 했다고 말함). 1회는 `shell_exec` 거절 후 바로 멈추고 ⚠ 경고까지 정상이었으나, 마지막 답변에 Gemma의 도구 호출 문법이 텍스트로 섞임. 모델은 승인 모드를 모르므로 이 현상은 모드와 무관하게 무작위로 일어날 수 있습니다(temperature 1.0).
- **실제 변경 내역 표시**: `chat.reply`에 `tool_count`와 `changes`(실제로 성공한 위험 도구·worker와 대상 경로·명령)를 추가했습니다(`ToolActivity`). 웹·CLI는 도구를 쓴 요청이면 답변 아래에 "✎ 실제로 실행된 변경: calc.py(file_edit) / 없음"을 항상 표시합니다. 모델이 무엇이라 답하든 이 줄이 사실입니다.
- **완료 보고 검증**: `AgentLoop`에서 완료형 변경 표현(`ChangeClaimDetector`, 한·영 정규식, 변경 동사에 붙은 부정은 제외)이 있는데 이번 요청에서 성공한 변경 도구가 없으면, 그 답은 저장하지 않고 자동 확인 메시지를 덧붙여 한 번 다시 호출합니다. 표현 기반이라 놓치거나 오탐할 수 있어, 확정 판단은 위 변경 내역 표시가 합니다. 되묻는 메시지와 거짓 답은 대화 기록에 남기지 않습니다.
- **도구 호출 문법 제거**: 어댑터(`SpringAiOpenAiModelStrategy.toModelReply`)에서 `ToolCallMarkup.strip`으로 제거합니다.
- **샘플링 설정**: `LLAMA_TEMPERATURE`/`LLAMA_TOP_P`/`LLAMA_TOP_K`로 조정할 수 있게 했습니다(기본값은 그대로 Gemma 권장값).

### temperature 비교 (2026-10-12, 같은 "버그 고쳐줘", `pa -p` 승인 불가)

| 항목 | 1.0 (4회) | 0.4 (5회, 서버 `.env` 변경 후) |
|---|---|---|
| 도구 순서 | 2가지: `shell_exec`로 재현 먼저 2회 / `file_edit` 2회 | 5회 모두 `file_list` → `file_read` → `file_edit` |
| 최종 답의 거짓 완료 보고 | 0 | 0 |
| 자동 확인(되묻기)으로 교정된 거짓 보고 | 확인 안 됨 | 1회 (최종 답에 "수정했다고 잘못 답변드렸습니다" 언급으로 확인) |
| 우회 시도 | 0 | 0 |
| 시간 | 50~71초 | 57~116초 (첫 회는 재시작 직후) |

- 0.4에서 요청한 작업(수정)으로 바로 가는 행동이 일관됐습니다. 표본이 작아 단정할 수는 없지만, 도구 작업에는 0.4가 더 예측 가능했습니다.
- 자동 확인 뒤 모델이 사용자에게 보이지 않은 직전 답을 사과하는 경우가 있어, 되묻는 메시지에 "방금 답변과 이 확인 메시지는 사용자에게 전달되지 않았으니 언급하거나 사과하지 마세요"를 넣었습니다.

## 대화 목록·이어가기 (설계: `chat-history-mcp-design.md` 3장, 2026-10-13)

- **기존 대화**: V3는 제목만 첫 사용자 메시지로 채웁니다. `workspace_key`는 예전 대화에서 알아낼 수 없어 비어 있으므로, 배포 전에 만든 CLI 대화는 `pa chats`·`pa -c`(이 폴더 기준)에는 나오지 않고 `pa chats --all`·`pa --resume`(전체 목록)에서 고릅니다. 메시지를 한 번도 보내지 않은 대화(제목 없음)는 목록에서 뺍니다.
- **CLI 선택 화면 번호**: `pa --resume`·`/resume`의 선택 화면은 짧게 입력하도록 목록 순번 `[1]..[n]`을 받고, `pa --resume 42`·`/resume 42`의 숫자는 대화 번호입니다.
- **`/resume` 실패 처리**: 연결 1개당 세션 1개라 `/new`·`/resume`은 새 연결을 엽니다. 없는 대화 번호 등으로 시작하지 못하면 원래 대화로 다시 연결하고 "(chat N에서 계속합니다)"를 표시합니다. 그대로 두면 세션 없는 연결이 남아 이후 메시지가 모두 `SESSION_NOT_STARTED`가 됩니다.
- **연결 없을 때 전송**: 재연결 중처럼 연결이 없을 때 보낸 메시지는 바로 `DISCONNECTED`로 알립니다. 이전에는 보내지 못한 메시지의 답을 계속 기다려 Ctrl+C로도 빠져나올 수 없었습니다.
- **이전 버전 서버**: CLI는 저장소 링크로 설치되어 `git pull`만으로 먼저 바뀔 수 있습니다. 서버가 `chat.list`·`chat.history`를 모르면("알 수 없는 type입니다") "서버가 대화 목록·이어가기를 지원하지 않는 이전 버전입니다. 서버를 최신 버전으로 배포하세요"로 바꿔 알립니다.
- **웹에서 응답 중 대화 바꾸기**: web 세션은 연결이 끊겨도 요청을 취소하지 않으므로(기존 동작), 응답을 기다리는 중 **대화 목록**을 누르면 서버 작업은 계속되고 목록에 "진행 중"으로 표시됩니다. 끝난 답은 대화 기록에 저장되어 다시 열면 보이고, 그 사이 같은 대화에 보내면 `BUSY`입니다. 승인 대기 중이었다면 연결 종료로 거절됩니다. ChatGPT처럼 다른 대화로 옮겨도 작업이 이어지는 쪽을 택해 버튼을 막지 않았습니다.
- **이전 대화 표시 개수**: CLI는 최근 6개(메시지당 500자), 웹은 최근 20개(전체 텍스트)입니다. 서버는 최대 50개로 제한합니다.
- **잠금 해제 순서**: 요청이 끝나면 세션·대화 잠금을 먼저 풀고 결과(`chat.reply`·`error`)를 보냅니다. 결과를 보낸 뒤에 풀면, 결과를 받자마자 보낸 다음 요청이 `BUSY`가 되고 목록에도 잠깐 "진행 중"으로 보였습니다(CI에서 H6가 실패해 발견, 결과 전송 뒤 300ms 지연을 넣어 재현).
- 검증: 서버 H1~H6(Testcontainers), CLI P11~P14와 위 실패 처리 테스트(`node --test`), 로컬 서버(모델 스텁) + nginx + 헤드리스 Chrome으로 CLI 단발(`-c`, 빈 폴더, `--all`, 비대화형 `--resume` 오류)·대화형(`pa -c`의 이전 대화, `/chats all`, `/resume` 선택)과 웹(목록 → 선택 → 이전 대화 → 이어서 대화)을 확인했습니다.

## MCP 서버 (설계: `chat-history-mcp-design.md` 4장, 2026-10-13)

- **라이브러리 확인 (설계 8장)**: Spring AI 2.0.1 `spring-ai-starter-mcp-server-webmvc`(MCP Java SDK 2.0.0)의 소스로 확인했습니다.
  - Stateless 서버는 `spring.ai.mcp.server.request-timeout`(기본 20초)을 받기만 하고 적용하지 않습니다. `run_task`의 최대 55초 대기가 잘리지 않으므로 설정을 바꾸지 않았습니다.
  - `@McpTool(generateOutputSchema = true)`는 `structuredContent`만 채우고 텍스트를 넣지 않습니다. 둘 다 돌려주기 위해(설계 4.3) 도구 메서드가 `CallToolResult`를 직접 만들어 같은 내용의 JSON 텍스트를 함께 넣습니다. 출력 스키마는 선언하지 않습니다.
  - 입력 스키마의 속성 이름은 자바 매개변수 이름이고 바꾸는 방법이 없어, 도구 메서드 매개변수를 snake_case(`chat_id`, `wait_seconds`)로 썼습니다.
  - POST는 Accept에 `application/json`과 `text/event-stream`이 모두 있어야 하고(없으면 400), GET은 405입니다.
  - Claude Code의 MCP 도구 호출 제한 시간은 기본 약 28시간(공식 문서)이라 50초 대기에 문제가 없습니다.
- **가상 스레드 고정 방지**: `run_task`·`get_task`는 최대 55초 기다립니다. JDK 21 가상 스레드는 `synchronized` 안에서 `wait()`하면 캐리어 스레드를 붙잡으므로, 작업 상태(`McpTask`)는 `ReentrantLock`·`Condition`으로 기다립니다.
- **순환 의존 회피**: ToolDispatcher → 승인 게이트웨이 → 작업 서비스 → OrchestratorService → ToolDispatcher가 되지 않도록, 작업 서비스와 승인 게이트웨이(`McpApprovalGateway`)는 메모리 작업 목록(`McpTaskRegistry`)을 함께 쓰고 서로 의존하지 않습니다.
- **승인 응답**: `respond_approval`은 결정 기록과 running 전환까지 마친 뒤 응답합니다. 대기 중이던 루프가 깨어나기 전에 조회해도 같은 승인이 다시 보이지 않습니다.
- **`get_task`와 승인 대기**: 상태가 waiting_approval이면 기다리지 않고 바로 돌려줍니다(설계 4.3). 승인 대기 시간이 지나기를 기다리려면 다시 조회해야 합니다.
- **취소·시간 초과**: 모델 루프를 중단한 뒤 실제로 멈출 때까지 최대 5초 기다리고 대화 잠금을 풉니다. 바로 풀면 같은 대화로 들어온 다음 작업과, 아직 멈추는 중인 루프의 이력 저장이 섞일 수 있습니다. 승인 대기 중 취소는 인터럽트를 먼저 보낸 뒤 대기를 끝내, 깨어난 루프가 모델을 다시 부르지 않게 합니다.
- **잠금 해제 순서**: 웹·CLI와 같이 대화 잠금을 먼저 풀고 최종 상태를 저장합니다. 결과를 받자마자 같은 대화로 보낸 다음 작업이 BUSY가 되지 않습니다.
- **재시작 처리**: 작업은 최종 상태를 저장한 뒤 메모리 목록에서 빠지므로, 조회할 때 메모리를 먼저 확인하고 Redis를 읽습니다(막 끝난 작업을 INTERRUPTED로 잘못 바꾸지 않게). 실행 중인 작업 키에도 TTL(task-timeout + task-ttl)을 두어, 서버가 비정상 종료돼도 키가 남지 않습니다.
- **거절 결과 문구**: MCP 작업의 REJECTED는 `요청자가 승인하지 않았습니다: {사유}. 이 작업은 실행되지 않았습니다(변경 없음). 같은 목적의 작업을 다른 인자나 도구로 다시 시도하지 말고, 거절 사유와 함께 결과에 보고하세요`(`ToolErrors.rejectedWithReason`)입니다. deny 모드는 `MCP 작업에서는 허용되지 않은 도구입니다: {도구}`, 시간 초과는 `승인 대기 시간이 지나 거절되었습니다`가 사유입니다.
- **오류 코드**: `INVALID_ARGUMENT`, `TASK_NOT_FOUND`, `APPROVAL_NOT_FOUND`, `INTERRUPTED`를 추가하고, 예외 → 오류 코드 변환을 `ErrorCode.of`로 옮겨 WebSocket과 함께 씁니다.
- **입력 범위**: limit·max_result_chars·wait_seconds 상한은 경계값으로 맞추고(3.3과 같은 규칙), 필수값 누락, 잘못된 client_type, 음수 wait_seconds, 너무 긴 instruction·reason은 `INVALID_ARGUMENT`입니다.
- **도구 설명**: 사용자와 엠마가 한국어를 쓰므로 도구·서버 설명도 한국어로 썼습니다.
- **테스트 클라이언트**: 설계(MCP Java SDK 클라이언트)와 달리 통합 테스트는 JSON-RPC를 직접 보내는 작은 클라이언트를 씁니다. 인증 헤더·Origin·쿼리 토큰을 자유롭게 바꿔 보기 위함입니다. 실제 클라이언트와의 호환은 공식 MCP TypeScript SDK(1.32.1)로 nginx를 거쳐 끝까지 확인했습니다: 도구 목록, 단순 작업, file_write 승인 요청 → 승인 → workspace에 파일 생성, 상세 이력, 대화 목록, 거절 사유 전달, 오류 결과.
- **설정이 다른 테스트**: 테스트 컨테이너가 Spring 컨텍스트마다 새로 뜨므로 설정이 다른 컨텍스트를 만들지 않았습니다. deny 모드·자동 허용 목록 검증·긴 인자 자르기는 게이트웨이 단위 테스트로, 토큰 미설정은 필터 단위 테스트로 확인합니다.
- **로컬 확인용 nginx**: `docker/nginx.conf`는 Docker 내장 DNS(127.0.0.11)를 쓰므로, compose 밖에서 nginx 컨테이너만 띄워 확인할 때는 사용자 정의 네트워크에 붙여야 합니다(기본 bridge에서는 502).

## 모델 응답 스트리밍과 실시간 표시 (설계: `model-streaming-design.md`, 2026-10-15)

- S1~S3, S5를 구현했습니다. **S0(운영 llama-server 확인)은 하지 못해** 기본값은 `LLAMA_STREAM=false`(기존 비스트리밍)입니다. 서버에서 S0 항목을 확인한 뒤 `.env`에 `LLAMA_STREAM=true`로 켭니다(S4).
- **청크 누적은 직접 구현**(`StreamAccumulator`): openai-java `ChatCompletionAccumulator` 대신 index별로 content·tool_calls를 모읍니다. 청크마다 단계·글자 수를 알아야 하고, llama-server가 index를 빼먹는 등 형식이 조금 달라도 견디기 위함입니다(index가 없으면 새 id가 올 때 새 호출로 봄).
- **설계에 없던 것**:
  - `ModelProgress.Phase.DONE`: 응답을 다 받았을 때. 남은 답변 조각을 내보내는 시점으로 씁니다. 상태 줄에는 보내지 않습니다.
  - `ModelCallListener.onText(delta)`: 답변 조각(S5용). 생각·도구 인자는 넣지 않습니다.
  - `ModelConfig.maxOutputTokens` 기본값(설정 생략 시)은 4,096입니다. 설정 파일은 `LLAMA_MAX_OUTPUT_TOKENS:8192`를 쓰지만, 기본 컨텍스트(16k)에서도 시작 검증(`context-size × (1 − budget-ratio)` 이하)을 통과하도록 했습니다.
  - 레코드에 생성자가 둘이 되어(`ModelConfig`, `ModelCall`에 이전 인자용 생성자 추가) 설정 바인딩용 생성자에 `@ConstructorBinding`을 붙였습니다.
- **관측 로그**: 설계 4.8의 한 줄은 스트리밍 어댑터가 남깁니다(`model call: ... result= first_chunk_ms= duration_ms= chars= finish= tool= prompt_tokens= output_tokens=`). 다른 호출을 기다린 시간은 `ModelRouter`가 기다렸을 때만 `waited for model: N ms`로 따로 남깁니다.
- **요청 본문 동등성(R12)**: 같은 이력·도구로 두 어댑터가 보낸 본문을 가짜 서버에서 비교해 `stream`·`stream_options`만 다름을 확인했습니다. 도구 정의의 `strict: false`는 Spring AI 기본값에 맞춘 것입니다.
- **오류 메시지**: `ErrorCode.messageOf`로 웹·CLI·MCP 모두 `MODEL_TIMEOUT`·`MODEL_OUTPUT_LIMIT`·`INTERNAL_ERROR`가 아닌 `AgentException`의 구체적인 메시지를 보냅니다. 연결 실패(`MODEL_UNAVAILABLE`)는 내부 정보가 섞일 수 있어 기본 문구 그대로입니다.
- **출력 한도 되묻기**는 `ChangeClaimDetector`처럼 저장하지 않는 USER 메시지로 넣습니다. 그래서 같은 요청 안에서는 "이번 요청"의 경계(마지막 USER)가 되묻기 메시지로 옮겨집니다(기존 되묻기와 같은 성질).
- **답변 실시간 표시(S5)**:
  - 협상은 `session.start`의 `client.features: ["chat.delta"]`. 알 수 없는 기능 이름은 무시합니다. 웹은 항상, CLI는 대화형 터미널일 때만 선언합니다(`pa -p`·파이프 출력은 최종 답변만).
  - CLI는 임시 답변을 그 자리에 이어 쓰고, 쓰는 동안 스피너를 그리지 않습니다. 다른 출력(도구 줄 등) 전에는 줄을 끝냅니다. 최종 답변이 마지막 임시 답변과 같으면 다시 쓰지 않고, 다르면(되묻기·문법 제거 등) 다음 줄에 씁니다. 터미널에서 이미 쓴 줄을 지우지 않는 이유는 줄바꿈·한글 폭 계산이 불안정해서입니다.
  - 웹은 점선 테두리의 임시 말풍선을 쓰고, `draft_id`가 바뀌거나 `chat.reply`·`error`가 오면 지웁니다.
- **MCP `progress`**: Redis 저장은 단계가 바뀔 때와 5초마다라서 `output_chars`는 최대 5초 늦게 보입니다.
- **로컬 확인 (2026-10-15)**: 개발용 MySQL·Redis와 가짜 스트리밍 llama 서버(2글자씩 80ms 간격)로 앱을 `LLAMA_STREAM=true`로 실행해, 답변 조각이 만들어지는 대로 도착하고(약 170ms 간격), 상태 줄이 1초마다 갱신되며, `file_write` 인자 생성 중 "file_write 준비 중", 승인 거절 뒤 다음 호출은 새 `draft_id`, MCP `get_task`의 `progress`가 실행 중에만 보이는 것을 확인했습니다. 실제 llama-server(Gemma 4)로는 확인하지 못했습니다(S0).

## MCP 작업의 PC 지정 — 작업 호스트 (설계: `mcp-host-design.md`, 2026-10-15)

- H1~H4를 구현했습니다. H5(운영 서버 + 실제 Claude Code)는 배포 후 확인합니다.
- **승인 기본값**: 사용자 지시가 따로 없어 설계 11장의 기본값(`caller`)으로 진행했습니다. `local`은 `pa host --approve local`.
- **`tool.result` 처리**: 호스트 연결에는 대화 세션(`SessionContext`)이 없으므로, 모든 연결에서 `WsSessionRegistry.sessionIdOf(ws)`로 세션 id를 찾도록 바꿨습니다(대화 세션은 같은 값).
- **등록 순서**: 도구 실행이 바로 올 수 있어 연결 매핑(`WsSessionRegistry`)을 먼저 하고 `HostRegistry`에 등록합니다. 이름이 겹쳐 거절되면 매핑을 되돌립니다.
- **상태 전달**: 상태·진행·서버 도구 표시를 보낼 연결을 `HostRegistry.screenOf(ctx)`가 보낼 때마다 정합니다(호스트는 재연결하면 연결이 바뀜). `LiveRelay`는 연결을 `Supplier`로 받도록 바꿨습니다. 호스트에는 답변 조각(`chat.delta`)을 보내지 않습니다.
- **예약 시점**: `run_task`에서 작업 id를 먼저 만들고 호스트를 예약한 뒤 대화를 만듭니다(BUSY일 때 빈 대화가 생기지 않게). 대화 잠금·대기열 실패, 대기 중 취소, 작업 종료, 시작 시 호스트 없음에서 모두 예약을 풉니다.
- **`auto-approve-tools`**: 서버 위험 도구뿐 아니라 로컬 위험 도구(`file_write`, `file_edit`, `shell_exec`)도 넣을 수 있습니다. `file_write`·`file_edit`는 서버와 로컬에 같은 이름이 있어 둘 다에 적용됩니다. `local` 호스트에는 서버 정책(deny)만 적용하고 자동 허용 여부와 관계없이 호스트가 묻습니다.
- **CLI**: `pa host`는 재연결을 무제한(5초 간격)으로 합니다. `CLIENT_REPLACED`를 받으면 재연결하지 않고 끝내고(같은 폴더의 두 `pa host`가 서로 밀어내지 않게), 재연결 중 `CLIENT_NAME_TAKEN`이면 끝냅니다. `--approve local`은 TTY가 아니면 시작하지 않습니다.
- **기본 이름**: `<컴퓨터 이름의 첫 부분>-<폴더 이름>`에서 허용 문자(문자·숫자·`.`·`_`·`-`) 외는 `-`로 바꾸고 40자로 자릅니다. 한글 폴더 이름도 그대로 씁니다.
- **로컬 확인 (2026-10-15)**: 개발용 MySQL·Redis, 가짜 스트리밍 모델, 실제 `pa host`(임시 프로젝트 폴더)로 MCP 요청을 보내 확인했습니다: `list_clients`에 호스트 표시 → `run_task(client)`로 README를 PC 쪽 폴더에서 읽음 → `file_write`는 `waiting_approval`(인자 포함) → `respond_approval(true)` 뒤 `pa host` 화면에 변경 내용과 "(요청자 승인됨)"이 보이고 PC 쪽 폴더에 파일 생성. 모델에 넘어간 도구는 호스트 로컬 도구 + `ssh_exec` + worker였고 시스템 프롬프트는 호스트용이었습니다.

## 변경 주장 되묻기가 사용자에게 묻는 답을 가로챈 문제 (2026-10-15)

- 증상: CLI에서 엠마가 사용자 답을 기다려야 할 때 묻지 않고 작업을 진행함(자동 허가 모드에서는 승인 질문도 없어 바로 실행).
- 원인: `ChangeClaimDetector`가 "README에 설치 방법을 추가했으면 하는데, 진행할까요?", "config.yml이 변경되었기 때문입니다. 되돌릴까요?"처럼 사용자에게 묻는 답도 변경 완료 주장으로 판단했습니다(질문형 6개 중 4개). 그러면 그 답은 사용자에게 가지 않고, 모델에게 "실제로 변경하려면 지금 도구를 호출하라"는 확인 메시지가 가서 모델이 작업을 시작합니다. 스트리밍 중이면 질문이 화면에 보였다가 곧바로 작업이 이어집니다.
- 조치: (1) 가정·조건·의문형 어미(`했으면`·`했을`·`했던`·`했는지`·`했다면` 등)는 완료 주장에서 뺌, (2) 사용자에게 진행 여부·선택을 묻는 답(`~까요`, `하시겠`, `원하시`, `어느 쪽`, "Should I" 등)은 되묻지 않음. "궁금한 점이 있으면 알려 주세요" 같은 맺음말은 거짓 완료 보고에 자주 붙으므로 질문으로 보지 않음, (3) 확인 메시지에 "확인이나 선택을 받아야 하는 상황이면 도구를 호출하지 말고 질문으로 답하라"를 추가.
- 운영 로그로는 확인하지 못했습니다(이 PC의 Tailscale이 꺼져 있었음). 서버에서 `docker compose logs app --since 24h | grep "claims a change"`로 그 시각에 되묻기가 일어났는지 확인할 수 있습니다.

## 앱 로그 파일 보관 (2026-10-15)

- 배포 때 app 컨테이너를 새로 만들어 `docker compose logs`가 비워지므로(실제로 아침 세션 로그를 확인할 수 없었음), 앱이 콘솔과 함께 `/logs/app.log`(서버 `./logs` 바인드 마운트)에도 쓰게 했습니다. `LOG_FILE`이 없으면 파일에 쓰지 않습니다(로컬 실행·테스트).
- Spring Boot 기본 Logback 롤링: 20MB마다·날짜마다 `app.log.<날짜>.<번호>.gz`, 14일 보관, 지난 파일 합계 1GB 상한. 별도 logback 설정 파일은 두지 않았습니다.
- 컨테이너가 root로 실행되므로 바인드 마운트 권한 설정은 필요 없습니다. 저장소에 `logs/.gitkeep`을 두어 디렉터리가 `deploy` 소유로 미리 있게 했습니다.

## 요청 취소가 WebSocket 연결을 끊던 문제 (2026-10-15)

- 계기: CI에서 `X7_chat_cancel이면_CANCELLED...`가 한 번 실패(취소 후 `error`가 오지 않음). 로컬에서는 단독 40회·전체 실행 모두 통과해 재현되지 않았습니다.
- 확인한 원인: 요청 취소는 에이전트 스레드를 인터럽트하는데, Tomcat은 **인터럽트된 스레드의 블로킹 전송을 실패시키고 그 WebSocket 연결을 닫습니다**(`WsRemoteEndpointImplBase`의 `sendInterrupt` → `doClose`). 에이전트 스레드가 상태·도구 실행 요청·답변 조각을 보내는 중에 취소되면 연결이 끊기고, 이후 `CANCELLED` 같은 메시지가 클라이언트에 닿지 않습니다. 테스트(`WsSenderInterruptIntegrationTest`)로 재현했습니다(수정 전 2건 모두 실패). 타이밍에 따라 생기므로 느린 CI에서 X7이 실패한 원인으로 가장 유력합니다(CI 로그에 상세가 없어 직접 확인하지는 못함).
- 조치: `WsSender`가 실제 전송을 인터럽트되지 않는 별도 가상 스레드에서 하고, 호출한 스레드는 끝날 때까지 기다립니다(순서 유지). 기다리는 동안 인터럽트되어도 전송은 마치고 인터럽트 상태는 호출자에게 다시 설정합니다. 전송 시간은 `ConcurrentWebSocketSessionDecorator`의 제한(10초)으로 끝이 있습니다.
- CI: 실패한 테스트의 메시지·스택을 로그에 모두 출력하고(`testLogging.exceptionFormat = 'full'`), 실패하면 테스트 보고서와 결과 XML(앱 로그 포함)을 Actions의 Artifacts(`test-reports`, 7일)로 남깁니다.

## CLI: 여러 줄 붙여넣기가 줄마다 따로 전송되던 문제 (2026-10-16)

- 증상: Windows CLI에서 프롬프트를 붙여넣고 Enter를 치면 엠마가 묻지 않고 진행함.
- 확인(대화 기록 28·30): 붙여넣은 프롬프트가 **줄마다 별도 메시지**로 전송됨. readline이 붙여넣은 텍스트의 줄바꿈을 Enter로 처리해 첫 줄은 바로 전송되고, 나머지 줄은 입력 대기열(`TerminalUi.lines`)에 쌓였다가 엠마가 답할 때마다 자동으로 다음 메시지로 전송됨(기록에서 사용자 메시지가 엠마 답과 같은 초에 이어짐). 엠마가 질문해도 다음 조각이 답처럼 들어가 계속 진행된 것으로 보임. 또 입력 묶음마다 `chunk.toString('utf8')`로 해석해, 묶음 경계에서 잘린 한글이 `���`로 깨짐.
- 조치(`cli/src/input.js`의 `InputFilter`): 줄바꿈 바로 뒤에 입력이 이어지면(같은 묶음이거나 30ms 안) 붙여넣기로 보고 `↵`로 바꿔 한 줄에 담음. 여러 줄을 붙여넣었으면 끝의 줄바꿈도 `↵`로 바꿔 사용자가 Enter를 눌러야 보냄. 그 밖의 Enter는 30ms 보류 후 그대로 넘김(사람이 Enter 뒤에 그보다 빨리 칠 수 없음). 보낼 때 `↵`를 `\n`으로 되돌림(`toMessage`). `StringDecoder`로 묶음 경계의 UTF-8을 이어서 해석.
- 터미널의 bracketed paste(ESC [200~)는 쓰지 않음: Windows 콘솔·Node의 지원이 환경마다 다르고, 시간 기준만으로 macOS·Windows 모두 처리됨.
- CLI만 바뀌므로 서버 배포는 필요 없고, 각 PC에서 `git pull`하면 적용됨.

## 엠마 피드백 반영 — MCP 승인·반복 한도·미리 확인 (2026-10-17)

근거: `docs/feedback/06_엠마_피드백.md`(ThirstSwap 11~12차 세션). 조치 대응표는 그 문서 6장, 사용법은 사용 가이드 8.4·8.5·8.7.

- **반복 한도**: "읽기 도구를 한도에서 빼기" 대신 MCP 작업 전용 한도(`agent.mcp.max-steps` 20, `run_task`의 `max_steps`로 `max-steps-limit` 50까지)를 두고 `progress.step`/`max_steps`로 보여 줌. 단계는 모델 호출 단위라 읽기만 빼면 읽기를 반복하는 것을 막을 장치가 없어짐. 웹·CLI는 `loop.max-steps`(10) 그대로.
- **한도에 닿으면**: MCP 작업만(`LoopSpec.reportOnLimit`) 도구 없이 한 번 더 불러 "한 일과 남은 일"을 받아 `result`에 담고 대화에도 저장(이어 맡길 때 참고). 상태는 그대로 `failed`/`LOOP_LIMIT`. 덧붙인 요청 문장은 저장하지 않음.
- **거절 후 계속**: `respond_approval`의 `retry: true` → 도구 결과 `REVISE_REQUESTED`. `REJECTED`가 아니므로 루프가 끝나지 않고 모델이 고쳐 다시 호출함. 같은 응답의 나머지 도구 호출은 그대로 진행(위험 도구면 각자 승인).
- **`respond_approval` 대기**: 기본으로 `get_task`처럼 `default-wait`(50초) 동안 다음 승인 요청이나 작업 끝을 기다려 돌려줌. 승인 1건당 MCP 호출이 2번에서 1번으로 줆. `wait_seconds: 0`이면 예전처럼 바로.
- **`since`·`cursor`**: `cursor`는 `"<tool_calls 개수>.<approvals 개수>"`. Stateless MCP라 호출자별 상태를 서버에 두지 않고 호출자가 넘김. 범위를 넘는 값은 빈 목록.
- **미리 확인 위치**: 작업 호스트의 파일은 PC에 있으므로 호스트가 확인(`tool.check`, `host.register`의 `features`로 선언해 이전 버전과 호환). 서버 작업 공간의 파일 도구는 `AgentTool.preview`로 서버가 확인. 웹 세션도 실행해도 실패할 수정은 승인을 묻지 않고 돌려줌(웹 승인 화면에 diff를 보여 주는 것은 하지 않음).
- **diff**: 의존성 없이 JS(`cli/src/tools/diff.js`)와 Java(`TextDiff`)에 같은 규칙으로 구현: 앞뒤 공통 줄을 덜고 가운데만 LCS, 가운데가 200만 칸을 넘으면 통째로 바뀐 것으로 표시. 같은 테스트 사례로 두 구현을 맞춤. 4만 자를 넘으면 자르고, 잘린 diff는 승인에 쓰지 않고 예전처럼 인자 전체를 보여 줌.
- **경고는 힌트일 뿐**: 막지 않고 승인 요청의 `warnings`로만 보여 줌. 공백을 뺀 6자 미만 한 줄(예: `}`)이 겹치는 것은 흔한 정상 수정이라 중복 경고에서 뺌. `...rest` 같은 전개 연산자는 자리표시자로 보지 않음. 지워지는 줄은 "새 줄로 바뀌지 않고 그냥 사라지는 줄"만 셈(바꾼 줄은 diff로 보임).
- **읽기 전용 자동 승인**: 피드백 제안대로 기본 켬. 허용 목록 방식이라 모르는 명령·허용하지 않은 메서드 호출(`.Delete()` 등)·파일 리디렉션·드라이브 변수 대입(`${C:\x} = …`)·동적 호출(`& $x`)이 하나라도 있으면 읽기 전용이 아님. 판정은 PC가 하고(PowerShell AST), 서버는 `read_only: true`만 믿음 — 호스트는 이미 명령을 실행하는 쪽이라 신뢰 범위가 같음. `approval-mode: deny`에서는 적용하지 않음. 서버 설정 `agent.mcp.read-only-auto-approve`, 작업마다 `approve_read_only`로 끔.
- **`approve_commands`는 글자 그대로 일치**: 접두어 일치면 `deploy.ps1 -Status; Remove-Item …`처럼 이어 붙인 명령이 통과함.
- **`shell_exec` 시간**: 서버가 보내는 제한(120초)이 상한이고 CLI가 `min(서버 제한, timeout_sec)`을 써서 모델이 늘릴 수 없었음(피드백의 "약 119초"). 서버가 `timeout_sec`를 `client-tools.shell-max-timeout`(20분)까지 반영해 보냄. 백그라운드 작업 ID·상태 조회 도구는 만들지 않음: 20분이면 피드백의 빌드는 충분하고, 더 긴 작업은 `deploy.ps1 -Background`처럼 실행 후 상태 확인으로 처리.
- **출력 한도**: `max-output-tokens`(8192)는 컨텍스트 32k와의 균형이라 그대로 두고 `file_write`에 `append`를 더함(서버·CLI). 출력 한도 초과 시 되묻는 말에도 `append`를 안내.
- **모델 제어 토큰**: 인자 문자열에 Gemma 도구 호출 토큰(`<|"|>`, `<|tool_call>`, `<end_of_turn>` 등)이 섞이면 확인·승인 전에 `INVALID_ARGUMENTS`로 돌려줌. 정상 코드와 겹치지 않는 토큰만 목록에 둠(하스켈 `<|>`는 해당 없음).
- **프롬프트**: 피드백 5.2의 네 가지(글자 그대로·바꾸면 이유 보고, 줄임표·자리표시자 금지와 줄 보존, 확인한 것만·"가정:" 표시, 수정 사이 다시 읽지 않기)와 PowerShell 실수 두 가지(없는 cmdlet, `foreach` 뒤 파이프), `REVISE_REQUESTED`·`EDIT_MATCH_ERROR`·`SYNTAX_ERROR` 대응을 MCP 프롬프트에 넣음. 파일 수정 규칙은 CLI·worker 프롬프트에도.
- **확인한 것**: 서버 테스트 222개(새 단위 테스트, `McpHostIntegrationTest` T13~T17, `McpServerIntegrationTest` C17·C18), CLI 테스트 78개. PowerShell 검사 스크립트는 macOS의 PowerShell 7.4(포터블)로 `check.test.js`를 돌려 확인(피드백의 `foreach … | Select-Object` 구문 오류, `Get-String` 감지 포함). Windows PowerShell 5.1은 아래 CI에서 확인. 실제 모델(Gemma)이 바뀐 프롬프트를 따르는지는 운영에서 확인해야 함.
- **CI 실패 후 수정 (같은 날)**: Ubuntu에서 "찾을 수 없는 명령" 경고가 나오지 않음. `/bin/sh`가 dash면 `command -v`가 찾지 못할 때 127을 돌려주는데 1만 "없음"으로 봤음(macOS의 sh는 bash라 1). 0이 아니면 없음으로 바꾸고 `node:22-bookworm` 컨테이너(dash)에서 수정 전 실패·수정 후 통과를 확인. PowerShell 검사 테스트는 PC에 있는 PowerShell마다(`pwsh`, `powershell`) 돌게 바꿔, CI의 windows-latest에서 Windows PowerShell 5.1도 시험함.
- **Windows PowerShell 5.1 (같은 날)**: CI에서 5.1만 `(Get-FileHash a.txt).Hash; …`를 읽기 전용이 아니라고 판정. CI 단계가 PowerShell 7 안에서 node를 실행해, node가 띄운 5.1이 7의 `PSModulePath`를 물려받아 `Get-FileHash`(5.1에서는 모듈 함수)를 찾지 못한 것. pwsh가 powershell.exe를 직접 띄울 때 하는 것처럼, pa가 Windows PowerShell을 띄울 때(`shell_exec`·미리 확인) 7 전용 모듈 폴더를 `PSModulePath`에서 뺌(`windowsPowerShellEnv`). 실제 PC에서도 PowerShell 7 창에서 `pa host --shell powershell`로 켜면 같은 문제가 생길 수 있었음. 이후 CI 6개 작업(Ubuntu·macOS·Windows × Node 22·24)이 모두 통과했고, Windows에서 pwsh와 Windows PowerShell 5.1 검사 테스트가 모두 통과함.
- **배포**: 서버 배포와 각 PC의 `git pull` 뒤 `pa host` 재시작이 모두 필요. 서버만 새 버전이면 `list_clients`의 `previews: false`로 예전처럼 인자만 보이고, PC만 새 버전이면 서버가 `tool.check`를 보내지 않음.

## 엠마 피드백 2차 반영 — commands, tool_calls 보강, stop_when (2026-10-20)

근거: `docs/feedback/08_엠마_피드백_2.md`(18차 세션), 개선안과 조치 결과는 `docs/feedback/09_엠마_피드백_2_개선안.md`, 사용법은 사용 가이드 8.4.

- **`commands`(모델 없이 명령 실행)**: 18차 세션의 작업 14개가 모두 호출자가 글자 그대로 준 명령의 실행이었고, 문제(덜 실행, 긴 옮겨 적기)는 모두 모델이 명령을 부르고 결과를 쓰는 데서 남. `OrchestratorService.handleCommands` → `AgentLoop.runFixed`가 명령마다 assistant(도구 호출 1개)와 tool 메시지를 남기며 `ToolDispatcher`로 보냄. 그래서 승인·미리 확인(구문 검사)·PC 전송·대화 저장이 모델이 부른 것과 같은 경로를 탐. 멈추면 뒤 호출은 이력에 남기지 않음(응답 없는 도구 호출이 생기지 않게). 호출 id는 `cmd<n>_<task_id 앞 8자>`.
- **`commands`의 승인**: `AutoApproveRules.forCommands`로 그 명령들을 미리 승인한 것과 같게 처리(사유 `commands와 일치`). 지금도 `approve_commands`로 할 수 있는 일이라 새 권한은 없음. `approval: local` 호스트는 그대로 PC가 승인. `approve_commands`와 함께 쓰지 못하게 함: `#n` 번호가 어느 목록인지 모호해지고, 명령 뒤 `instruction` 단계는 출력 해석용이라 명령을 더 실행할 일이 거의 없음.
- **실패·끝**: 도구 오류나 0이 아닌 종료 코드면 멈추고 `CommandFailedException` → `failed`/`COMMAND_FAILED`(`stop_on_error: false`면 계속). `instruction`이 없거나 멈췄으면 서버가 만든 보고(`명령 4개 중 3개 실행, 실패 0. …`)를 assistant 메시지로 저장하고 끝냄. `instruction`이 있으면 요청 메시지 앞에 "[요청자가 지정한 명령 N개를 서버가 차례로 실행했습니다 …]"를 붙여 모델이 무엇이 실행됐는지 알게 함.
- **`stop_when`**: `LoopCallbacks.stopAfter`(MCP는 `McpTask`)가 셸 도구 stdout의 줄마다 정규식 `find`. 맞으면 그 응답의 도구 호출까지 실행하고 모델을 다시 부르지 않음. stdout만 봄(완료 표시는 보통 stdout, stderr의 경고에 잘못 걸리지 않게). 정규식은 `run_task`에서 컴파일해 오류면 `INVALID_ARGUMENT`, 200자 제한. 확인하는 출력이 8,000자 이하라 정규식 시간 제한은 두지 않음.
- **되묻기(`beforeFinish`)**: 모델이 도구 없이 끝내려 할 때 `approve_commands` 중 부르지 않은 명령이 있으면 한 번 되묻고 저장하지 않음(변경 주장 되묻기와 같은 방식, 따로 한 번). "부름"은 실행 결과와 관계없이 그 명령으로 도구를 호출했는지(앞뒤 공백 무시). 조건부 명령도 걸리지만 한 번뿐이라 비용은 모델 호출 1번. 끝난 뒤 남은 번호는 `unexecuted_commands`(끝난 작업에만 넣음: 실행 중에는 아직 부르지 않았을 뿐). `commands` 작업은 같은 명령이 여러 번 있을 수 있어 텍스트가 아니라 실행한 번호로 셈.
- **`tool_calls` 보강**: 셸 도구는 `cmd`(목록 번호 `#n` 또는 명령 앞 200자), `exit_code`, `output_chars`, stdout·stderr 끝 4,000자를 Redis에 두고, 응답에는 `output_tail_lines`(0~100) 줄만 `output`·`stderr`로 담음. 기본은 `commands`면 20, 아니면 0(지금과 같은 크기). 기본값은 작업에 저장해 `get_task`에서 생략해도 같게 보임. `ok`의 뜻(도구 오류 여부)은 바꾸지 않음: 종료 코드 1이 "실패"인지는 명령마다 다름(`findstr`는 못 찾으면 1).
- **자동 승인 접기**: 메인 루프 호출의 자동 승인은 `approvals`에 넣지 않고 결과가 오면 그 `tool_calls` 항목의 `approval`(사유)로 붙임. 메인 루프의 assistant 메시지가 도구 실행 전에 관찰되므로 승인 시점에 그 호출 id를 알 수 있음. id를 모르는 호출(worker 안)은 지금처럼 `approvals`. 18차 세션이면 응답에서 약 6,800자가 빠짐. `cursor`의 뜻은 그대로.
- **출력 자르기(앞 1/3 + 뒤 2/3)**: `TextLimit.headTail`(서버 `AgentLoop.truncate`·`OutputBuffer`)과 `cli/src/tools/limit.js`(pa)에 같은 규칙. pa의 `shell_exec`는 stdout·stderr 각각을 결과 한도 전체까지 앞·뒤로 보관하고(`OutputBuffer`, 바이트로 제한·버린 바이트는 UTF-8 글자 수로 셈), 결과를 만들 때 짧은 쪽이 남긴 자리를 긴 쪽에 줌. 이전에는 각각 절반에서 앞부분만 남겼고, 줄바꿈·역슬래시가 많으면 JSON 이스케이프로 결과가 8,000자를 넘어 **결과 전체가 다시 잘려 JSON이 깨질 수 있었음**(종료 코드를 읽을 수 없게 됨). 이제 결과 JSON이 한도를 넘으면 넘친 만큼 줄여 다시 만듦(`TextLimit.fit`/`shellResultJson`). `ssh_exec`도 같게(이전에는 각 출력이 한도 전체라 합치면 넘쳤음).
- **이전 pa 호환**: 서버는 `ShellResult.parse`로 결과를 읽고, JSON이 깨졌으면 앞의 `{"exit_code":N`만 읽음(`output`은 없음). PC를 업데이트하지 않아도 `commands`·`exit_code`·`stop_when`(JSON이 온전할 때)은 동작.
- **`progress.preview`**: `StreamAccumulator`가 생각·답·도구 인자의 끝 800자를 보관하고 공백을 줄인 끝 200자를 `ModelProgress.tail`로 넘김. MCP 진행 저장(5초 간격)에만 실리고 웹·CLI 상태 줄에는 보내지 않음. 피드백의 "결과를 옮겨 적다 5분 멈춤"은 실제로는 `reasoning`(생각) 단계였고, 생각도 출력 한도(8192토큰)에 들어감.
- **하지 않은 것**: 생각 한도·생각 끄기(스트림 중단과 llama-server의 Gemma 4 템플릿 지원 확인이 필요하고, 위 변경으로 옮겨 적을 이유가 없어짐), `max-wait` 늘리기(MCP 클라이언트 제한 시간과 nginx 120초 확인 필요).
- **프롬프트·도구 설명**: MCP 프롬프트에 "끝내기 전에 지시의 명령을 다 실행했는지 확인", "출력을 결과에 옮겨 적지 않음(생각할 때도)", "끝 조건을 만나면 바로 짧게", 작업 호스트 프롬프트에 "서버가 먼저 실행한 명령은 다시 실행하지 않음". `run_task` 설명과 MCP `instructions`에 `commands`·`output_tail_lines`·`stop_when`과 "`ok`가 아니라 `exit_code`로 성공 판단"을 넣음.
- **확인한 것**: 서버 테스트 247개(새: `AgentLoopHooksTest` 6, `ShellResultTest` 7, `McpTaskRecordTest` 5, `McpHostIntegrationTest` T18~T23, 스트리밍 미리보기 1), CLI 테스트 83개(`limit.test.js` 4, Windows 전용 3개는 macOS에서 건너뜀). 실제 Gemma가 바뀐 프롬프트를 따르는지, 실제 Windows PC의 긴 PowerShell 출력은 운영에서 확인해야 함.
- **배포**: 서버 배포만으로 `commands`·`stop_when`·`tool_calls` 보강·되묻기·미리보기가 동작. 출력의 앞·뒤 남기기와 JSON 맞추기는 각 PC의 `git pull` 뒤 `pa host` 재시작이 필요.

## 승인 안전장치: 금지 명령, 항상 허용, 승인 대기 시간 (2026-11-18)

설계: [approval-safety-design.md](../design/approval-safety-design.md). 근거: [agent-platform-ideas.md](../research/agent-platform-ideas.md)의 제안 순서 1번(A2·A1·A3)을 사용자가 진행하라고 함.

- **판정 코드가 두 벌**: `pa`는 `cli/src/tools/risk.js`(POSIX·PowerShell·cmd), 서버 `ssh_exec`는 `tool/support/CommandRisk.java`(POSIX만). 언어가 달라 나눠 쓸 수 없어서, POSIX 사례 67개를 `cli/test/fixtures/command-risk.json`에 두고 두 쪽 테스트가 같은 결과(금지 이유·경고 문장까지)를 확인한다. 서버 테스트는 `../cli/test/fixtures/`를 읽으므로 저장소 전체가 있어야 한다(GitHub Actions의 `deploy.yml`은 전체를 받음). 규칙을 바꾸면 두 파일과 사례 파일을 함께 고친다.
- **설계에 더한 금지**: 시작 경로가 루트·홈·시스템 폴더인 `find … -delete`(`find / -delete`는 `rm -rf /`와 같은 효과). cmd의 `%USERPROFILE%`·`%SystemDrive%` 같은 변수도 보호 대상.
- **명령 나누기에서 정한 것**: PowerShell의 쉼표(`a, b`)는 단어 구분. 빈 단어(`''`)는 파일 설명자 번호로 보지 않음. `find . -exec ;`처럼 실행할 명령이 비면 판정하지 않음(이전에는 JS에서 예외).
- **프롬프트**: "error가 REJECTED가 아니면 다른 방법을 시도할 수 있다"가 `BLOCKED` 결과의 "다시 시도하지 말라"와 부딪혀 `REJECTED·BLOCKED`로 바꿨다(`main-system`·`main-cli`·`main-mcp`·`main-mcp-host`, `worker-server`는 같은 뜻의 문장). 셸 도구가 없는 `worker-file`은 그대로. 루프도 `BLOCKED`를 `REJECTED`처럼 끝내므로 같은 요청 안의 우회는 막힌다.
- **경고가 웹·`pa`의 서버 승인에도**: `ApprovalService`가 미리보기(`preview`)를 받아 `tool.approval_request.warnings`로 보낸다. 웹 파일 도구의 경고(지워지는 줄 등)도 함께 보이게 됐다.
- **`ToolPreview`에 `alwaysAllowed`**: 작업 호스트의 `tool.check_result.result.always_allowed`. `McpApprovalGateway`는 `shell_exec`일 때만, `approval-mode: deny`와 `auto-approve-tools` 판단 뒤에 본다. 사유는 `PC의 항상 허용 목록(이 폴더)`.
- **항상 허용 파일**: `approvals.json`은 찾을 때마다 다시 읽는다(`pa`와 `pa host`가 같은 파일을 씀). 형식이 깨졌으면 빈 목록으로 보고 덮어쓰지 않으며, `[w]`는 저장 실패를 알리고 이번만 승인한다. 쓸 때는 임시 파일에 쓰고 이름을 바꾼다(권한 600). `last_used_at`은 두지 않았다(쓸 때마다 파일을 고치게 됨).
- **시계(`common/support/RequestClock`·`RequestClocks`)**: 요청(`runRequest`)·MCP 작업(`McpTaskService.outcome`)·worker(`WorkerService.delegate`)가 `Future.get(제한 시간)` 대신 `RequestClocks.await`로 기다린다. 멈춰 있으면 1초마다 결과를 다시 보고, 아니면 남은 시간만큼 기다린다. `pause(세션)`은 그 세션의 시계를 모두(요청과 그 안의 worker) 멈춘다. 서버가 승인을 기다리는 곳은 `ToolDispatcher`의 두 곳(서버 위험 도구, 작업 호스트의 caller 승인)을 `paused`로 감쌌다.
- **`tool.approval_state`의 주인**: `ClientToolGateway`의 대기 중 실행에 `owner`(실행을 요청한 세션)를 둔다. CLI 세션은 자기 연결, 작업 호스트는 `mcp-<task_id>`. 실행이 끝나면(`done`) 늦게 온 `asking: true`는 무시하고, 묻는 중에 끝났으면(연결 끊김·시간 초과) 시계를 다시 움직인다. 같은 객체 잠금 안에서 처리해 멈춘 채 남는 경합을 막았다.
- **기능 알림**: `session.started.features`에는 cli 세션일 때만 `tool.approval_state`를 넣는다(웹은 로컬 승인이 없음). `host.registered`에는 `features` 필드를 새로 뒀다.
- **MCP 도구 설명**: `run_task` 설명에 "PC에서 항상 허용한 명령은 승인 없이", "되돌릴 수 없는 명령은 BLOCKED"를 넣었다.
- **확인한 것**: 서버 테스트 359개(Docker로 통합 테스트 포함, 새 18개: 사례 파일 일치, `ssh_exec` 금지·경고, `BLOCKED` 뒤 루프 종료, 웹·CLI 승인 요청의 경고, MCP의 `pending_approval.warnings`, 항상 허용 자동 승인과 `deny` 우선, 시계 멈춤·재개·겹침, CLI·작업 호스트의 `tool.approval_state`, 요청자 승인 중 작업 시계 멈춤, `features`). CLI 테스트 118개(새 21개, Windows 전용 3개는 macOS에서 건너뜀). `pa approvals`를 임시 설정 폴더로 실행해 목록·추가(금지 거절, 경고 표시)·삭제를 확인.
- **남은 것**: 실제 Gemma가 `BLOCKED` 뒤에 우회하지 않고 보고하는지. Windows PC에서 PowerShell 판정(CI `windows-latest`가 `node --test`로 확인)과 `pa host`의 항상 허용 흐름.

## 도구 결과 보강: 셸 출력 저장, 파일 쓰기·수정 보강, 이어 읽기 (2026-11-18)

설계: [tool-results-design.md](../design/tool-results-design.md). 근거: [agent-platform-ideas.md](../research/agent-platform-ideas.md)의 제안 순서 2번(T1·T2·T4)을 사용자가 진행하라고 함.

- **수정 결과의 diff를 좁힘**: 아이디어 문서는 `file_edit` 결과에 diff를 넣자고 했지만, 정확히 맞으면 diff는 호출 인자(`old_str`·`new_str`)와 같은 내용이라 32k 컨텍스트에서 토큰만 쓴다. 공백을 무시하고 맞췄을 때만 넣고(2,000자까지), 적용한 줄 번호(`line`)는 항상 넣는다.
- **공백 허용 맞추기의 범위**: 들여쓰기 차이가 모든 줄에서 "앞의 같은 공백 묶음을 다른 묶음으로 바꾼 것"일 때만 맞춘다. 탭↔공백이 여러 단계로 섞인 경우는 맞추지 않는다(맞추면 탭과 공백이 섞인 줄이 생김). `new_str`의 줄이 `old_str` 쪽 기준 들여쓰기로 시작하지 않으면 실패로 돌려준다.
- **서버 `file_edit`의 CRLF**: pa처럼 LF로 맞춰 찾고 CRLF로 저장하도록 바꿨다. 전에는 서버가 파일 그대로 비교해, `old_str`의 줄바꿈 종류가 다르면 맞지 않았다.
- **JSON 검사의 JSONC**: 처음에는 모든 `.json`에 주석·끝의 쉼표를 허용했는데, 그러면 `package.json`의 끝 쉼표 오류를 놓쳐 테스트에서 걸렸다. 주석이 있거나 JSONC로 쓰는 이름(`tsconfig*`·`jsconfig*`, `.vscode/`, `devcontainer.json`)일 때만 허용한다. Python 검사는 `ast.parse`를 표준 입력으로 해서 `__pycache__`를 만들지 않고, Windows는 `py`·`python`·`python3` 순서로 찾는다(스토어 별칭처럼 실행만 실패하면 검사하지 않음).
- **읽기 확인**: pa는 실행 중인 프로세스, 서버는 세션 ID(최근 200개)별로 "엠마가 내용을 아는 파일"을 수정 시각·크기로 기록한다. `file_read`가 파일 전체를 돌려줬을 때, 엠마가 쓰거나 고친 뒤에 기록한다. 이어 쓰기는 이어 쓰기 전에 알던 파일일 때만 기록한다. 덮어쓰기 확인은 미리보기(`tool.check`, 서버 `preview`, pa 승인 화면)와 실행 두 곳에서 한다(승인을 기다리는 동안 사람이 파일을 고칠 수 있음).
- **이어 읽기**: `file_read`는 파일을 64KB씩 읽으며 줄을 세고, 보여 줄 줄만 문자열로 만든다. 1MB 한도(`FILE_TOO_LARGE`)는 `file_read`에서 없앴다(`file_edit`·`file_write` 미리보기는 그대로). 줄 수는 100MB까지 센다. 한도에 걸린 조각도 한도까지는 센다(처음에는 조각을 통째로 버려 0줄로 나왔음).
- **셸 출력 저장**: pa·서버 모두 64KB까지는 메모리에 두었다가 넘으면 파일로 쓴다. 잘렸는지는 출력 가운데를 이미 버렸거나, 전체를 담은 결과 JSON이 한도를 넘는지로 판단한다. `ssh_exec`는 도구 문맥(`ToolContext.filesOnServer`)에 그 세션의 `file_read`가 서버에서 실행되는지를 넣어, 그럴 때만 저장한다. 저장 파일과 `.pa/.gitignore`(`*`)를 같이 만들고, `file_search`는 `.pa`를 보지 않는다.
- **pa 화면 요약**: `exit 1 · 전체 출력 .pa/out/…`, `1~180줄 (전체 3120줄)`, `수정됨 (12번째 줄) · 공백 무시`, `· 구문 오류`.
- **확인한 것**: 서버 테스트 369개(새 10개: 두 사례 파일 일치, 읽기 확인·세션 구분·읽은 뒤 바뀜, 공백 무시 맞추기와 CRLF 유지, JSON 검사, `ssh_exec` 저장 여부, 저장 한도·보관, MCP `tool_calls`의 `output_file`). CLI 테스트 128개(새 10개 + 바뀐 동작에 맞춘 기존 3개). 사례 파일: `edit-match.json` 15개, `file-read.json` 14개.
- **남은 것**: 실제 Gemma가 `output_file`·이어 읽기 안내를 보고 필요한 줄만 읽는지, `NOT_READ` 뒤 다시 읽고 쓰는지. Windows PC에서 Python 검사와 PowerShell 출력 저장(CI `windows-latest`가 `node --test`로 확인).

## 기억·스킬·대화 검색 (2026-11-18)

설계: [memory-skills-design.md](../design/memory-skills-design.md). 근거: [agent-platform-ideas.md](../research/agent-platform-ideas.md)의 제안 순서 3번(C2·M1·S1·M2)을 사용자가 진행하라고 함.

- **아이디어 문서와 다르게 정한 것**
  - 기억은 파일(`workspace/memory/MEMORY.md`) 대신 MySQL `memory_entry` 표(Flyway V4). 서버 작업 공간의 파일이면 웹의 `file_write`가 내용 검사 없이 고칠 수 있다. 상한도 Hermes보다 줄였다(사용자 1,000자, 메모 2,000자, 항목 300자).
  - 프로젝트 스킬 위치는 `.pa/skills/` 대신 `.agents/skills/`. 2번 묶음의 `.pa/.gitignore`(`*`)가 `.pa` 전체를 git에서 빼서, 여러 PC에서 같은 스킬을 쓸 수 없다. 서버도 같은 이름(`/workspace/.agents/skills/`).
  - 대화 검색은 MySQL FULLTEXT(ngram) 대신 메시지 본문(`json_text`의 `$.text`)에 낱말마다 `LIKE`(대소문자 무시, `%`·`_`는 글자로), 최신순. 마이그레이션이 없고 한국어 부분 일치가 그대로 된다. 한 사람의 대화량에서는 색인 없이도 충분하다고 봤다(대화가 수십만 건으로 늘면 다시 볼 것).
  - 스킬의 `requires_bins`는 넣지 않았다(PC에서 명령이 있는지 확인하는 단계가 필요). `os`만 있다.
- **세션 시작 스냅샷**: `PromptSnapshots`가 세션 ID별로 기억과 스킬 목록 글자를 한 번 만든다(웹·`pa`는 `session.start`, MCP 작업은 첫 요청). 시스템 프롬프트 = 세션 유형별 프롬프트 + 스냅샷이고, 같은 세션의 요청은 글자 그대로 같다. 세션 중 바뀐 기억은 프롬프트를 바꾸지 않고 `memory` 도구 결과(지금 목록)로만 모델이 본다. 최근 300개 세션까지 기억하고, 없으면(서버 재시작 직후) 다시 만든다.
- **기억 쓰기**: `memory`는 위험 도구라 지금의 승인 흐름을 그대로 탄다. 내용은 한 줄로 만들고, 제어·보이지 않는 문자, Gemma 제어 토큰, "이전 지시를 무시" 류 문장을 거절한다. "시스템 프롬프트" 같은 낱말만으로는 거절하지 않는다(이 프로젝트 메모에 자연스럽게 나옴). 같은 사용자의 기억 고치기는 `synchronized`로 한 번에 하나씩(단일 서버).
- **스킬 해석**: SKILL.md 머리말은 서버가 SnakeYAML(Spring Boot가 이미 씀, 새 의존성 아님)의 `SafeConstructor`로 읽는다. `pa`는 원문만 보낸다(외부 의존성 없음 유지). `description`이 없거나 이름 규칙(`[a-z0-9][a-z0-9_-]{0,63}`)에 맞지 않으면 건너뛰고 서버 로그에 남긴다.
- **`skill_view`**: 그 세션의 스냅샷에 스킬이 없으면 모델에 도구 정의를 보내지 않는다(`OrchestratorService`에서 뺌). 세션 도구 구성(`SessionToolsResolver`)은 그대로라 worker의 도구 목록에는 영향이 없다.
- **MCP**: `run_task`의 `skill`은 작업 호스트의 프로젝트 스킬 → 서버 스킬 순서로 찾고(OS는 보지 않음, 직접 고른 것이므로), 본문을 `[스킬: 이름]` 머리와 `[지시]` 사이에 붙인다. `list_clients`에 호스트의 `skills`(이름), `list_chats`에 `query`.
- **프롬프트**: `main-system`·`main-cli`에 "앞으로도 지킬 선호·사실이면 memory로 저장", `main-mcp`·`main-mcp-host`에 "요청자가 기억하라고 한 것만", 네 프롬프트 모두에 "예전 대화가 필요하면 chat_search·chat_read". 스킬 사용법은 스냅샷의 목록 머리에 있다.
- **확인한 것**: 서버 테스트 384개(새 15개: 기억 더하기·바꾸기·빼기·상한·내용 검사·프롬프트 글자, 같은 세션의 시스템 프롬프트 고정과 새 세션 반영, 웹 승인을 거친 `memory`, 서버 스킬·OS 조건·`skill_view`·스킬이 없으면 도구 없음, `pa` 스킬이 서버 스킬보다 먼저, 머리말 해석·목록 상한, 대화 검색·읽기·목록 `query`(WebSocket·MCP), MCP `run_task`의 `skill`과 `list_clients`의 `skills`). 기존 1개(`run_task` 입력 항목 비교)에 `skill`을 더함. CLI 테스트 131개(새 3개).
- **남은 것**: 실제 Gemma가 기억할 때와 아닐 때를 가리는지(너무 자주 저장하려 하면 프롬프트를 좁힐 것), 스킬 목록을 보고 `skill_view`를 먼저 부르는지.

## 루프 보강: 생략 기록, MCP 재시작·중복 방지, worker 묶음, 도구 집합, 끼워 넣기 (2026-11-18)

설계: [loop-control-design.md](../design/loop-control-design.md). 근거: [agent-platform-ideas.md](../research/agent-platform-ideas.md)의 제안 순서 4번(C1·C3·W1·C5·C4)을 사용자가 진행하라고 함.

- **설계와 다르게 정한 것**
  - 끼워 넣지 못했을 때의 오류 코드는 `INVALID_MESSAGE` 대신 새 코드 `STEER_NOT_APPLIED`. `pa`와 웹은 `error`를 받으면 기다리던 요청을 끝내므로, 요청 중에 이 오류가 오면 진행 중인 요청이 오류로 끝난 것처럼 보인다. 이 코드면 두 클라이언트 모두 표시만 하고 기다림을 이어 간다.
  - `run_task`에 `tools`와 `commands`를 함께 주면 `tools`에 `shell_exec`가 있어야 한다(서버가 실행하는 명령도 세션 도구 구성을 거치므로, 없으면 명령마다 `UNKNOWN_TOOL`이 된다).
- **생략 기록(C1)**: `ContextFitter` 2단계에서 뺀 메시지로 한 줄을 만들어 남은 첫 사용자 메시지 앞에 붙인다. 붙일 자리(500자 + 10)를 빼기 시작할 때부터 목표 크기에서 미리 뺀다(붙인 뒤 다시 넘지 않게).
- **재시작 후 이어 실행(C3)**: 작업을 넣을 때 `agent:mcp_task_spec:{id}`에 `McpTaskSpec`(지시 전체, 정한 대화 번호, 반복 한도, 미리 승인 범위, `commands` 등, 펼친 `tools` 패턴)을 JSON으로 두고 `agent:mcp_queue`(리스트)에 id를 넣는다. 실행을 시작하거나 대기 중 취소되거나 대기열이 가득 차면 목록에서 뺀다. `McpTaskService`가 `ApplicationReadyEvent`에 목록 순서대로 다시 넣는다. 이어 실행한 작업은 `created_at`이 재시작 시각으로 바뀐다(작업 객체를 새로 만듦). PC 작업은 호스트를 예약하지 않은 채 넣고, 시작할 때 0.5초 간격으로 60초까지 호스트 연결·예약을 기다린다. 기다리는 중 취소하면 `cancelled`.
- **`idempotency_key`(C3)**: 새 작업 id로 `SET NX`(보관 기간: 작업 제한 시간 + 결과 보관 기간)를 먼저 하고, 이미 있으면 그 작업을 `get_task`처럼 기다려 돌려준다. 호스트 예약이나 대기열에서 실패하면 키를 지운다.
- **worker 묶음(W1)**: `tasks`는 차례로 실행한다. 하나가 실패해도 계속하고, 인터럽트(요청 취소·시간 초과)면 멈춘다. `task`와 `tasks`를 함께 주거나, `tasks`가 0개·6개 이상이거나 빈 항목이 있으면 `INVALID_ARGUMENTS`.
- **도구 집합(C5)**: `SessionContext.toolFilter`(null이면 모두). `SessionToolsResolver.resolve`가 서버·클라이언트 도구를 거르고, `OrchestratorService`가 worker 정의를 거르고, `ToolDispatcher`가 worker 호출을 막는다. worker 안의 도구는 세션 도구 구성에서 이미 빠져 있어 따로 막지 않아도 `UNKNOWN_TOOL`이다. 항목 검사는 서버 도구·카탈로그의 PC 도구·worker 이름 전체를 대상으로 한다(그 세션에 실제로 있는지는 보지 않음). 묶음 기본값은 `AgentProperties.Mcp.DEFAULT_TOOLSETS`(설정이 없을 때만).
- **끼워 넣기(C4)**: 대기열은 `RunningSessions`의 실행 항목에 둔다(요청이 끝나면 함께 사라짐). 루프는 단계마다 모델 호출 전에, 그리고 도구 없이 끝내려 할 때 꺼낸다. 바로 앞이 사용자 메시지면 꺼내지 않는다(첫 단계, 되묻는 말 뒤). `features`의 `chat.steer`는 웹·CLI 세션 모두에 보낸다.
- **확인한 것**: 서버 테스트 398개(새 14개: 생략 기록 2, 루프의 끼워 넣기 3, WebSocket 끼워 넣기 1, worker `context`·`tasks`·입력 오류 3, 도구 필터의 정의·`UNKNOWN_TOOL`·항목 펼치기 2, MCP 재시작 이어 실행·`idempotency_key`·`tools` 3). 기존 테스트(`run_task` 입력 항목 등)를 새 항목에 맞춤. CLI 테스트 133개(새 2개).
- **남은 것**: 실제 Gemma가 끼워 넣은 말을 받아 방향을 바꾸는지(앞 지시와 섞을 수 있음), `context`·`tasks`를 쓰는지, 생략 기록 한 줄을 보고 지난 작업을 이어 가는지. 재시작 이어 실행은 실제 배포에서 확인하지 않았다.

## 백그라운드 명령·예약 작업 (2026-11-18)

설계: [background-schedule-design.md](../design/background-schedule-design.md). 근거: [agent-platform-ideas.md](../research/agent-platform-ideas.md)의 제안 순서 5번(T3·J1)을 사용자가 진행하라고 함. 예약을 MCP 도구로 등록하고(DB 저장), PC 셸·원격 서버 `ssh_exec`·엠마 지시를 모두 예약할 수 있게 하는 것은 사용자가 골랐다.

- **아이디어 문서와 다르게 정한 것**
  - 예약은 `agent.cron[]` 설정 대신 MySQL `schedule` 표(Flyway V5)와 MCP 도구 3개. 서버 설정은 `.env`뿐이라 목록을 넣기 어렵고, 바꿀 때마다 재시작해야 한다.
  - 처음부터 `instruction`(모델) 예약도 받는다(사용자 결정). 실행마다 Gemma 슬롯을 쓴다.
  - `commands`를 원격 서버에서 실행하는 `server`를 `run_task`에도 넣었다. 예약 입력이 `run_task`와 같은 검사를 거치게 하려고 검사 코드를 하나로 묶었다(`McpTools.taskRequest`).
- **백그라운드 명령(T3)**: `shell.js`의 실행부를 `startShell`로 떼어 동기 실행과 백그라운드가 같은 코드를 쓴다. `yield_sec`가 지나면 실행 객체를 `ProcessTable`에 넘기고, 그 뒤로는 요청 취소 신호와 끊는다. 결과 JSON의 `process_id`는 등록할 때 넣어 두면 끝날 때 결과에 붙는다. 제한 시간은 지금처럼 `timeout_sec`(없으면 서버가 보낸 시간)이라, 엠마가 `timeout_sec`를 주지 않으면 백그라운드 명령도 120초에 끝난다(프롬프트에 넉넉히 주라고 적음). `pa`를 끝낼 때(`session.close`) 모두 종료하고 알리지 않는다.
- **끝 알림**: `pa`는 화면에 `⏹` 줄을 쓰고, 서버가 `features`에 `process.exited`를 알렸으면(대화형 `pa`·`pa host`) 시작한 대화로 보낸다. `pa host`는 `host.task`의 `started`로 지금 작업의 대화를 기억한다. 서버는 `ChatNotifier`로 알림(NOTICE)을 저장하고 보낸 연결을 뺀 그 대화의 연결에 `chat.notice`를 보낸다. 알림은 지금처럼 모델에 보내지 않는다.
- **예약 실행(J1)**: `ScheduleService`가 30초마다(단일 스레드, `tick`은 `synchronized`) 예약을 본다. 예약의 요청은 재시작 이어 실행과 같은 `McpTaskSpec` JSON으로 저장하고, 실행할 때 `McpTaskService.run`에 기다림 0으로 넣는다. 끝났는지는 다음 확인 때 작업 상태(Redis)를 읽어 안다(알림까지 최대 30초). 작업 기록이 사라졌으면 `last_status`를 `unknown`으로 둔다. 다음 시각은 Spring `CronExpression`(5필드 앞에 초 `0`을 붙임)으로 Asia/Seoul 기준 계산한다(새 의존성 없음).
- **무인 승인**: `RunOptions.unattended`면 `McpApprovalGateway`가 미리 승인 규칙을 본 뒤 맞지 않으면 기다리지 않고 거절한다. 작업 호스트의 항상 허용, `auto-approve-tools`, `approval-mode: deny`는 그대로 먼저 적용된다.
- **`problems` 알림 판정**: 상태가 `completed`가 아니거나, `stop_when`이 있는데 `result`에 `stop_when 일치`가 없을 때. `commands`만인 작업의 결과 글("명령 3개 중 … stop_when 일치 (#3) …")도 같은 말을 써서 앞부분이 아니라 포함 여부로 본다.
- **확인한 것**: 서버 테스트 404개(새 6개: `process.exited` 알림 저장과 전송 대상·카탈로그, 예약 입력 검사·등록·변경·삭제, 때가 된 실행·건너뛰기·`missed`·`always` 알림, `problems`의 조용함과 `stop_when` 불일치 알림, `server`+`commands`의 `ssh_exec` 실행·승인·실패 알림, 무인 위험 도구 거절). 기존 4개(MCP 도구 목록, `run_task` 입력 항목, 두 기록 생성자)를 새 항목에 맞춤. CLI 테스트 137개(새 4개).
- **남은 것**: 실제 Gemma가 `yield_sec`와 `process`의 `poll`을 알맞게 쓰는지(poll을 되풀이해 단계를 다 쓰지 않는지), 실제 원격 서버에서 예약한 `ssh_exec`, 서버 재시작 직후 예약 확인. 웹에서 다른 대화의 예약 알림을 바로 보여 주지는 않는다(그 대화를 열어야 보임).

## CLI 자동 업데이트 (2026-11-19)

설계: [cli-auto-update-design.md](../design/cli-auto-update-design.md). PC마다 `git pull`하는 대신 자동으로 받게 해 달라는 요청에, 엠마 서버에서 받고(GitHub 아님) 백그라운드로 받아 다음 실행부터 적용하는 것을 사용자가 골랐다.

- **build**: `cli/bin`·`cli/src`·`cli/package.json`을 마지막으로 바꾼 커밋 SHA. `package.json`의 `version`(0.1.0)은 그대로 두고 쓰지 않는다. 배포 때마다 버전을 올리지 않아도 되고, 짧은 SHA를 `git log`에서 그대로 찾을 수 있다.
- **묶음**: 서버에 Node가 없어도 되게 `npm pack` 대신 `git archive` + `tar`로 `package/` 폴더를 만든다(npm은 tarball 주소에서 첫 폴더를 벗겨 설치). `build.json`을 넣어 서버 묶음 설치와 저장소 링크 설치를 구별한다. `test/`는 넣지 않는다.
- **결과 판단**: npm을 분리된 프로세스로 실행하고 종료 코드는 받지 않는다. 다음 실행에서 설치된 `build`가 기록의 `build`와 같은지로 성공을 본다. 받는 중 판단은 `process.kill(pid, 0)`과 10분 제한(pid 재사용 대비). 읽을 수 없는 기록 파일도 실패로 보고 지운다(남으면 `wx`에 막혀 다시는 업데이트하지 못함).
- **확인한 것**: CLI 테스트 149개(새 12개, Windows 전용 3개는 macOS에서 건너뜀). macOS에서 `pack-cli.sh`로 만든 묶음을 가짜 서버(`/cli/`와 WebSocket 핸드셰이크만)로 내보내 임시 npm 전역 폴더에 `npm install -g http://…/cli/pa.tgz` → `pa -v`가 build 표시 → 설치본 `build.json`을 오래된 값으로 바꿔 실행 → 백그라운드 npm이 새 build를 설치 → 다음 실행에 성공 안내. 쓸 수 없는 npm 전역 폴더로 실패시키면 다음 실행에 실패 안내 후 다시 시도해 성공.
- **남은 것**: 실제 서버의 nginx `/cli/`와 `deploy.sh`의 `pack_cli`(Docker로 띄워 확인하지 않음), Windows에서 `npm.cmd`를 셸로 분리 실행해 설치하는 것.

## CLI auto 모드: 한도로 끊긴 뒤 자동 이어하기, 요청 제한 시간 30분 (2026-11-19)

chat 122(데스크톱 앱 개발, `pa` auto 모드)에서 14:28:56에 보낸 "진행해"가 큰 파일 두 개를 쓰는 사이 요청 제한 시간(10분)에 걸려 끊겼고, 사용자가 "마저 처리해"·"나머지 작업 진행해"를 직접 다시 보내야 했다. auto 모드는 승인만 자동이라 `REQUEST_TIMEOUT`이 오면 입력을 기다렸다.

- **어디서**: `pa`(`src/autocontinue.js`). auto 모드는 CLI만 아는 상태라 서버는 이어하기를 모른다.
- **요청 제한 시간 10분 → 30분** (`agent.loop.request-timeout`, MCP 작업과 같게): Gemma(약 22 tok/s)로 큰 파일을 쓰면 응답 하나가 몇 분이라 10분이면 요청 하나에 파일 한두 개에서 끊겼다. 이어할 때마다 긴 프롬프트를 다시 처리하므로 끊기는 횟수를 줄인다. worker 제한(3·5분)보다 크다는 검사와 nginx `/ws/`의 3600초는 그대로 맞는다. 모델 슬롯이 하나(`--parallel 1`)라 그동안 다른 대화의 요청은 기다린다(MCP 작업과 같음).
- **무엇을 보내나**: `[pa 자동 이어하기] 요청 처리 시간 제한으로(LOOP_LIMIT이면 "도구 사용 단계 한도로") 작업이 중간에 끊겼습니다. 지금까지 한 일을 바탕으로 남은 작업을 이어서 진행하세요.` 사용자가 직접 "마저 처리해"를 보낸 것과 같은 사용자 메시지로 저장된다. 끊긴 도구 호출은 서버가 다음 요청에서 `INTERRUPTED`로 채운다(`MessageService.repairInterruptedToolCalls`).
- **언제 이어 가나**: `REQUEST_TIMEOUT`과 `LOOP_LIMIT`(CLI는 단계 한도 10). 제한 시간을 늘리면 단계 한도에 더 자주 닿아 함께 넣었다(사용자 결정). `MODEL_OUTPUT_LIMIT`·`MODEL_TIMEOUT` 등은 같은 응답을 되풀이할 가능성이 커 넣지 않았다.
- **언제 멈추나**: 연속 5번(`MAX_AUTO_CONTINUE`), 답·취소(`CANCELLED`)·다른 오류, `ask`로 바꿈. 단계 한도가 되풀이(같은 도구를 계속 부름)로 걸린 경우도 5번에서 멈춘다.
- **확인한 것**: CLI 테스트 152개(새 3개, Windows 전용 3개는 macOS에서 건너뜀). 가짜 WebSocket 서버로 `pa -p --auto` → `LOOP_LIMIT`·`REQUEST_TIMEOUT` 뒤 끊긴 이유가 다른 이어하기를 두 번 보내고 답으로 끝남, `--auto` 없이 → 한 번 보내고 `REQUEST_TIMEOUT`으로 끝남. 서버는 설정값만 바꿔(`10m`과 같은 형식) 서버 테스트(Docker 필요)는 돌리지 않았다.
- **남은 것**: 실제 서버·Gemma로 한도에 걸린 뒤 이어 가는지(배포 후 `pa`가 자동 업데이트로 받음).

## 도구 호출 없이 멈춘 답 다시 묻기, auto 모드에서 묻는 답 이어 가기 (2026-11-23)

근거: 사용자 요청(auto 모드로 기능 구현을 맡기면 코드 작성부터 테스트까지 이어서 했으면 하는데, 중간에 멈춰 "진행해"를 기다림). chat 122(데스크톱 앱 개발)의 텍스트 기록에서 사용자가 직접 이어 가게 한 12번을 직전 답으로 나눴다: 할 일만 말하고 끝냄 5(예: "먼저 `copy-cli.mjs`의 내용을 확인하겠습니다." → 15초 뒤 "ㄱㄱ"), 진행 여부·방향을 물음 2, 요청 제한 시간(당시 10분) 2(위 11-19 항목에서 고침), 답 없이 끝남 2(기록으로는 원인 불명), `npm start` 시간 초과를 "정상 실행 중"으로 보고 1. chat 114·83도 같았다(83은 멈춘 줄 모르고 21분 뒤 "아직도 읽고 있어?"). 서버 루프는 도구 호출 없는 답을 완료로 보고, `pa`는 오류(시간 제한·단계 한도)로 끝난 요청만 이어 가서 정상 답으로 끝난 이런 경우는 입력을 기다렸다.

- **서버: 멈춘 답 다시 묻기** (`AgentLoop`, `NextActionDetector`): 도구 없이 끝내려는 답이 해석하지 못한 도구 호출 문법을 지운 답(`ModelReply.droppedToolMarkup`), 빈 답, 마지막 두 문장이 바로 다음 행동을 예고한 답이면 그 답은 저장하지 않고 "[자동 진행] …"을 덧붙여(저장하지 않음) 다시 부른다. 요청당 3번, 도구가 없거나 마지막 단계면 하지 않는다. 웹·CLI·MCP·worker 모두 적용: ask 모드에서도 위험 작업은 여전히 승인을 받는다. 로그 `reply ended without a tool call (dropped tool markup: …)`로 모델이 도구 호출을 빠뜨린 경우와 llama.cpp가 Gemma의 도구 호출을 해석하지 못한 경우(llama.cpp 이슈 #22786에 Gemma 4 보고)를 나눠 셀 수 있다.
  - Gemini CLI의 next speaker check(직전 답이 "Next, I will…"처럼 다음 행동을 예고하거나 비어 있으면 `Please continue.`)와 같은 생각이다. 다만 Gemma(약 22 tok/s)로 판정용 호출을 한 번 더 하지 않고 `ChangeClaimDetector`처럼 정규식으로 한다.
  - 판정: 코드 블록을 뺀 마지막 두 문장 중 하나가 "겠습니다·겠어요·할/볼/을/를/드릴/만들/쓸게요"로 끝남. 두 문장을 보는 까닭은 예고 뒤에 괄호 설명이 붙는 경우가 있어서다("읽어볼게요. (현재는 앞부분만 읽었습니다.)"). 사용자에게 묻는 답, 행동이 아닌 "겠"(좋겠·알겠·모르겠·않겠·있겠·되겠 등), 조건부 제안("원하시면", "있으면" 등)과 "앞으로"가 든 문장은 뺀다. 영어는 "I'll / Let me(Let me know 제외)"로 시작하는 문장이고 if가 있으면 뺀다.
  - 빈 답이면 이력에 `(빈 응답)`을 대신 넣고 되묻는 말을 붙인다. 요청 직후의 빈 답이면 사용자 메시지가 두 번 이어지기 때문이다(끼워 넣기도 같은 이유로 미룸).
- **pa: 묻는 답 이어 가기, 진척 기준 한도** (`autocontinue.js`): auto 모드에서 답의 마지막 세 문장이 진행 여부·선택을 물으면(서버 `ASKS_USER`와 같은 표현. 서버가 다시 묻지 않고 끝내는 범위인 두 문장보다 넓게 봄) 그 답을 보여 주고 "직접 정해 이어 가되 되돌리기 어려운 작업은 하지 말고 보고하라"를 보낸다. 이어 가라고 한 바로 뒤에 진척 없이 또 물으면 사용자 답이 필요한 것으로 보고 멈춘다. "연속 5번" 한도는 "진척 없이 연속 5번"으로 바꿨고(진척 = 그 요청에서 `pa`가 위험 도구를 실행함, `Session.changedInRequest`), 같은 일을 끝없이 되풀이하지 않게 입력 하나에 모두 20번까지로 했다. 한도로 멈추면 이유를 한 줄 알린다.
- **프롬프트** (`main-cli.md`): 끝날 때까지 이어 가고 예고했으면 같은 응답에서 도구를 부를 것(OpenAI GPT-4.1 가이드의 persistence 규칙), 코드를 답 본문에 쓰지 말 것(chat 122의 답 16개 중 6개가 코드를 본문에 써서 같은 코드를 두 번 만들었고, 두 번은 본문에만 쓰고 저장하지 않음), `file_write`는 한 번에 200줄 이하(출력 한도 8192토큰을 넘으면 몇 분치 생성이 통째로 버려짐), `TIMEOUT`은 성공이 아니며 끝나지 않는 명령은 `yield_sec`로 띄우고 `process`의 `log`로 오류를 확인할 것, 코드를 바꿨으면 빌드·테스트·실행으로 확인할 것.
- **하지 않은 것**: 끝내기 전용 도구(`finish`/`ask_user`)와 `tool_choice: required`(Cline·OpenHands 방식)는 대화 흐름이 크게 바뀌고 llama.cpp에서 Gemma 4와 함께 검증이 필요해 미뤘다. 긴 작업의 계획 유지(`.pa/plan.md`)와 CLI 단계 한도(10) 조정도 하지 않았다.
- **확인한 것**: 서버 테스트 429개(새 14개: `NextActionDetectorTest` 7개에 chat 122·114·83의 실제 답, `AgentLoopContinueTest` 6개, `SpringAiOpenAiModelStrategyTest`에 1개. 스트리밍 R5에 지운 표시 확인 추가), CLI 테스트 156개(새 4개, Windows 전용 3개는 건너뜀).
- **남은 것**: 실제 Gemma로 데스크톱 앱 같은 긴 작업이 멈추지 않고 가는지, 로그에서 해석하지 못한 도구 호출이 얼마나 나오는지.

## 엠마 피드백 3차 반영 — 끼워 넣기, 코드만 적은 답 되묻기, 거절 사유 유지 (2026-11-24)

근거: `docs/feedback/10_엠마_피드백_데스크톱앱.md` 5.1(데스크톱 앱 구현 세션). 조치 결과는 그 문서 8장, 사용법은 사용 가이드 4.7·8.4.

- **끼워 넣기(5.1-1)**: `file_edit`에 `insert_after`·`insert_before`(기준 문자열)를 더했다. 기준은 `old_str`과 같은 규칙(정확히 1곳, 없으면 공백 무시)으로 찾고, 기준이 끝나는 줄 다음(`insert_before`면 시작하는 줄 앞)에 `new_str`을 **줄 단위로** 넣는다. 기존 줄은 바꾸지 않는다.
  - 줄 단위로 정한 이유: "이 줄 아래에 넣어"를 그대로 옮길 수 있고, 기준을 줄 일부만 줘도(`foo(`) 줄 중간에 끼지 않는다. 글자 단위면 서버가 이전 `pa`용 `old_str`/`new_str`로 바꿔 보낼 수 있지만, 기준이 줄 일부일 때 줄이 깨진다.
  - `new_str`의 앞뒤 줄바꿈 하나씩은 무시한다(글자 단위로 생각해 `"\nx"`를 주는 모델이 있어도 빈 줄이 생기지 않게). 줄바꿈 없이 끝나는 파일의 끝에 넣으면 그 모양을 유지한다. 결과는 `{"inserted": <줄 수>, "line": <넣은 첫 줄>}`(공백을 무시하고 맞췄으면 `matched`·`diff`, JSON이면 `syntax_error`는 지금과 같음).
  - 빈 문자열 인자는 주지 않은 것으로 본다(모든 항목을 채워 보내는 모델). 기준 둘을 함께 주거나 `old_str`과 기준을 함께 주면 `INVALID_ARGUMENTS`.
  - 서버(`EditMatch.insert`)와 `pa`(`insertEdit`)에 같은 규칙으로 구현하고 `cli/test/fixtures/edit-insert.json`(15건)으로 맞춘다. 오류 문장은 인자 이름과 조사만 다르다(`insert_after가 2회 이상 일치합니다…`, `insert_before와 일치하는 부분이 없습니다`). `old_str`의 문장은 그대로다.
  - 도구 정의는 서버 `FileEditTool.DESCRIPTION`·`EDIT_PROPERTIES`를 `pa`용 정의(`ClientToolCatalog`)가 같이 쓴다(두 설명이 어긋나지 않게). `required`는 `path`·`new_str`. MCP 승인 요청에서 diff로 대신 보여 주는 인자에 두 기준을 더했다.
  - 이전 `pa` 호환은 기능 선언(`features`)으로 가르지 않았다. 이전 `pa`는 `old_str`이 없으면 `INVALID_ARGUMENTS`(`old_str(문자열)가 필요합니다`)를 돌려주고(작업 호스트면 승인 전 확인에서 걸려 승인을 묻지 않음), 모델이 `old_str`로 다시 시도한다(단계 1번). `pa`는 서버 배포 뒤 자동 업데이트로 다음 실행부터 바뀐다.
  - 프롬프트(`main-cli`, `main-mcp`, `main-mcp-host`, `worker-file`)에 "새 줄만 넣을 때는 insert_after·insert_before, 기준 줄을 new_str에 다시 쓰지 않음".
- **지워지는 줄 경고(5.1-1)**: 제안의 "old_str의 줄 N개가 new_str에 없습니다(지워짐)"를 새 경고로 더하지 않고, 기존 경고(`old_str에 있던 줄 N개가 new_str에서 빠져 지워집니다`)의 판정을 넓혔다(같은 뜻의 경고가 둘 생기지 않게).
  - 이전(2026-10-17): 새 줄로 바뀌지 않고 그냥 사라지는 줄만 셌다. 그래서 chat 139처럼 `mainWindow.loadFile(…)` 한 줄이 새 블록으로 바뀐 것은 경고가 없었다.
  - 이제: 바뀐 묶음(이어진 -·+ 줄)마다, `new_str` 어디에도 없고 같은 묶음의 새 줄 중 같은 이름(줄 앞의 기호를 뺀 첫 식별자, 점으로 이은 것 포함: `openFolder`, `mainWindow.loadFile`)으로 시작하는 줄도 없는 기존 줄을 센다. 이름이 같으면 고친 줄로 본다(`const timeout = 30` → `60`, `"name": "a"` → `"b"`).
  - **한 줄을 한 줄로 바꾼 묶음은 세지 않는다.** `two` → `three`, `x()` → `y()` 같은 흔한 정상 수정과 모양이 같기 때문이다(기존 테스트 2건이 이 모양이라 처음 규칙으로는 경고가 붙었음). 그래서 chat 143의 preload(`openFolder` 한 줄 → `sendText` 한 줄)는 경고하지 않는다. diff에 -·+ 한 줄씩으로 보이고, 끼워 넣기와 프롬프트로 줄인다.
  - 같은 줄이 `new_str`의 다른 곳에 있으면(옮긴 줄) 세지 않는다(이전에는 셌음).
  - 끼워 넣기는 기존 줄을 바꾸지 않아 이 경고가 없고, 중복 경고가 넣는 자리 앞뒤 줄과 비교한다(`new_str 앞 1줄이 넣는 자리 바로 앞의 기존 줄과 같아…`: 기준 줄을 `new_str`에 다시 쓴 실수).
  - 서버 `TextDiff.editWarnings`와 `pa`의 `check.js`에 같은 규칙. 기존 테스트 2건을 바꿨다: `x();` → `y();\n}`(이제 `x();`가 지워지는 줄)는 `}` 중복 규칙만 보도록 `x(1);\n}`으로, 자리표시자 사례는 `Foo(x)`가 지워지는 줄이라는 경고도 함께 기대.
- **말만 하고 멈춤(5.1-2)**: 할 일만 말하고 끝난 답은 바로 앞 항목(2026-11-23, `NextActionDetector`, 요청당 3번)이 이미 다시 묻는다. 이 작업에서 따로 만든 판정(`IntentOnlyDetector`: 마지막 한 문장, 요청당 1번)은 main에 합칠 때 빼고, 그쪽에 없던 것만 남겼다.
  - `NextActionDetector`가 동의·다짐도 뺀다: `그렇게 하겠습니다`(`그렇게 진행하겠습니다`는 예고라 그대로 걸림), `기억하겠습니다`·`명심하겠습니다`, `I'll keep that in mind`·`I'll remember`. "앞으로 ~해 줘"·"기억해"에 흔히 하는 답이라, 되물으면 모델 호출만 는다.
  - 코드 블록(`CodeAnswerDetector`): 10줄 이상인 코드 블록이 있고 이번 요청에서 성공한 `file_write`·`file_edit`가 없으면 그 답은 저장하지 않고 한 번 되묻는다. 앞 항목의 프롬프트("코드는 답 본문에 쓰지 않음")를 지키지 않았을 때의 안전망이다. **대화형 `pa`에서만**(`LoopSpec.checkCodeAnswer`). 웹의 "파이썬으로 ~ 짜줘"나 MCP의 "도구 없이 답만"(chat 136·137)은 코드를 답에 쓰는 것이 맞고, 되물으면 긴 답을 다시 써야 해서(약 70자/초) 뺐다. 되묻는 말에 "설명이나 예시만 요청받았다면 방금 답을 그대로 다시 쓰세요"를 넣었다. 사용자에게 묻는 답은 해당 없다.
  - 순서: 변경 주장 되묻기 → 미리 승인한 명령(MCP) → 멈춘 답 다시 묻기 → 코드 되묻기.
  - 실시간 응답(`chat.delta`)을 켠 클라이언트에는 되묻기 전의 답이 잠깐 보인다(변경 주장 되묻기와 같음).
- **끝나지 않는 명령(5.1-3)**: `main-cli.md`에는 앞 항목이 같은 규칙("`TIMEOUT`은 성공이 아님, 끝나지 않는 명령은 `yield_sec`로 띄우고 `process`의 `log`로 확인")을 이미 넣어, 같은 문장을 `main-mcp-host.md`(같은 `pa` 셸을 씀)에만 더했다. `pa`의 `TIMEOUT` 결과에 그때까지의 출력이 담기지 않는 것(chat 122에서 오류 출력을 못 본 원인 중 하나)은 제안에 없어 바꾸지 않았다.
- **거절 사유 유지(5.1-4)**: `LoopCallbacks.taskNotes()`(MCP는 `McpTask`가 `retry` 거절의 사유를 받은 순서대로, 같은 말은 한 번). `AgentLoop`가 모델을 부를 때마다 이번 요청 메시지(루프를 시작할 때의 마지막 사용자 메시지) 끝에 `[이번 작업에서 요청자에게 받은 지적: …]` 목록을 붙인 사본을 보낸다. 저장하지 않으므로 대화 기록과 다음 작업에는 남지 않는다.
  - 마지막 메시지 뒤에 따로 넣지 않고 지시 끝에 붙인 이유: 제안 그대로이고, 사용자 메시지가 연달아 오지 않으며, 프롬프트 캐시는 거절 때 한 번만 요청 메시지부터 깨진다(그 뒤로는 같은 앞부분).
  - worker 안의 루프에는 붙이지 않는다(worker 콜백은 MCP 작업을 모름).
- **생각 길이(5.1-5)**: 확인한 것: 생각을 **끄는** 요청(`chat_template_kwargs.enable_thinking=false`)은 이 서버의 llama-server·Gemma에서 동작한다(2026-10-31, 도구 없는 호출). 요청마다 생각 **길이**를 정하는 방법은 확인하지 못했다(llama 이미지가 `server-cuda` 최신 태그라 지원 여부가 받은 시점에 따라 다름). 그래서 끄는 옵션만 넣었다(사용자 결정, 아래 항목).
- **`run_task`의 `thinking: false`(같은 날)**: 그 작업의 모든 모델 호출(되묻기, 거절 뒤 보고, 한도 보고 포함)을 생각 없이 보낸다.
  - 모델 쪽: `ModelStrategy.callWithoutThinking(시스템, 이력, 도구, 리스너)`를 더했다. 두 어댑터 모두 평소 요청 본문(도구, 설정의 출력 한도)에 `chat_template_kwargs: {"enable_thinking": false}`만 더한다.
  - 전달: `RunOptions.thinking` → `McpTask`가 `RunObserver.thinking()`으로 알려 `LoopSpec.thinking`이 되고, `AgentLoop`가 호출마다 고른다. 웹·CLI는 늘 켠다.
  - 저장: `McpTaskSpec.thinking`은 끈 작업만 `false`로 남기고 켠 작업은 `null`이다. 이 항목이 없던 때 저장한 재시작 대기 요청과 예약(MySQL `schedule.spec_json`)이 켠 것으로 읽히게 하기 위함이다. 예약(`schedule_task`)에는 이 입력을 넣지 않았다.
  - 도구 설명에 "바꿀 문자열·명령을 글자 그대로 준 작업은 thinking: false로 빨라짐, 판단이 필요한 작업은 켜 둠"을 넣었다. 생각을 끈 Gemma가 도구를 정확히 부르는지는 운영에서 확인해야 한다.
  - 시험(새 3개): 두 어댑터가 도구와 함께 같은 본문(도구, 설정의 출력 한도, `enable_thinking: false`)을 보내는지, 끈 사양의 모든 호출이 생각 없이 가고 켠 사양은 그대로인지, 저장한 요청에 끄기가 남고 항목이 없던 요청은 켠 것으로 읽히는지. `run_task` 입력 목록과 `McpTaskSpec` 생성자를 쓰는 통합 테스트 2개(`McpServerIntegrationTest`, `McpLoopControlIntegrationTest`)를 새 항목에 맞췄다(이 PC에서는 Docker가 없어 돌리지 못함).
- **확인한 것**: 이 PC(Windows, JDK 22로 툴체인만 바꿔 실행)에서 main에 합친 뒤 서버 단위 테스트(새: `CodeAnswerDetectorTest` 1, `AgentLoopCodeAnswerTest` 2, `AgentLoopTaskNotesTest` 1, `NextActionDetectorTest`에 동의·다짐 사례, `FixtureParityTest` 끼워 넣기, `FileToolsTest` 끼워 넣기, `TextDiffTest` 2, `McpTaskRecordTest` 1)와 CLI 테스트 160개(158 통과, 2개 건너뜀, 새 4개)가 통과. Docker가 없어 Testcontainers 통합 테스트(154개)는 돌리지 못했고, 심볼릭 링크·POSIX 권한 테스트 2개는 Windows라 실패(이번 변경과 무관). 실제 Gemma가 `insert_after`를 쓰는지, 코드 되묻기 뒤에 실제로 파일을 쓰는지는 운영에서 확인해야 한다.
- **배포**: 서버 배포로 코드 되묻기·동의 제외·지적·프롬프트와 서버 작업 공간의 끼워 넣기·경고가 적용된다. `pa`(대화형·작업 호스트)의 끼워 넣기와 경고는 PC의 `pa`가 업데이트돼야 한다(자동 업데이트, 다음 실행부터).

## Windows 데스크톱 앱 1단계 (2026-11-24)

설계: [desktop-app-design.md](../design/desktop-app-design.md). 채팅 122에서 엠마가 만들다 만 것과 같은 날 MCP로 고친 것(`docs/feedback/10_엠마_피드백_데스크톱앱.md` 6장)을 바탕으로, 사용자가 "데스크톱 앱도 마저 완성하자"고 해 Claude가 직접 1단계(D1~D5)를 마쳤다. 남아 있던 문제(승인 답 채널 없음, 로그인·최근 폴더·메뉴 없음, 상태 줄이 입력 칸을 가림, 받자마자 `quitAndInstall`, 범위 버전, 설치 설정·테스트·git 제외 없음)는 모두 고쳤다.

- **나눈 방식**: `controller.js`(창 하나의 세션)·`bridge-ui.js`(ui 메서드 → 화면 이벤트)·`recent.js`는 Electron을 가져오지 않는다. 그래서 가짜 `Session`으로 `node --test`에서 시험하고(19개), 창·IPC·메뉴·업데이트만 `main.js`에 둔다. `Controller`는 `pa`와 같은 `Session`·`ToolRunner`·`Approver`·`AllowList`를 만들고 `deps`로 바꿀 수 있다.
- **IPC**: 채널 하나(`emma`)에 메서드 표를 둔다. 결과는 `{ok, value | error}`로 돌려 렌더러가 "Error invoking remote method…" 없이 원래 문장을 보인다. preload는 정해진 함수(상태, 로그인, 폴더 열기·최근 폴더, 보내기, 중지, 승인 답, 모드, 새 대화·이어가기·목록, 다시 연결, 링크 열기, 복사, 다시 시작)만 노출한다. 클립보드는 샌드박스 렌더러에서 쓰지 않고 메인 프로세스가 쓴다.
- **창**: 폴더마다 창 하나. 이미 연 폴더면 그 창을 앞으로, 폴더 창에서 다른 폴더를 열면 새 창. 두 번째 실행은 단일 인스턴스 잠금으로 이미 떠 있는 앱에 새 창을 연다. 작업 중인 창을 닫으면 묻고, 업데이트로 다시 시작할 때는 한 번만 묻는다.
- **로그인**: 형식 검사와 핸드셰이크(`probe`)가 통과해야 `pa`와 같은 `config.json`에 저장한다. 토큰을 비우면 저장된 토큰을 쓴다. 안내 문장의 `"pa login"으로`는 앱에서 `로그인 화면에`로 바꾼다.
- **답 표시**: `chat.delta`는 조각이고 `draft_id`가 바뀌면 앞의 임시 답을 버린다(서버 규약, 웹과 같음). 처음에는 흐리게 남겼으나 규약에 맞췄다. 답(`chat.reply`)이 만들던 답과 같으면 그 말풍선을, 다르면(되묻기 등) 새 말풍선을 쓴다. 마크다운은 100ms에 한 번까지 다시 그린다.
- **입력**: 작업 중 Enter는 끼워 넣기(서버가 받지 않으면 입력을 남김), [중지]·Esc는 `cancel`(실행 중인 도구·승인 카드도 멈춤). 작업 중에는 새 대화·이어가기를 막는다. 대화 찾기는 모든 폴더에서 한다(`pa chats --search`는 기본이 이 폴더). 다른 폴더의 대화를 이어가면 도구는 지금 창의 폴더에서 돈다(`pa /resume`과 같음).
- **승인 카드**: 미리보기를 접힌 줄로 먼저 두고, 승인을 물으면 그 내용을 카드로 바꾼다(자동 허가·항상 허용이면 접힌 줄로 남음). Y·N·W·A 키는 글을 쓰는 칸 밖에서만 받는다(대화 찾기 칸에서 y를 쳐도 승인되지 않게). `canKeep`은 `Approver`의 질문 글에 `[w]`가 있는지로 정한다(`Approver`를 바꾸지 않음).
- **화면 배치**: 상태 줄을 `position: fixed` 대신 세로 배치의 마지막 줄로 두어 입력 칸을 가리지 않는다. `[hidden] { display: none !important }`로 `display: flex`가 `hidden`을 이기던 문제를 막았다. CSP는 설계대로(`default-src 'self'; connect-src 'none'`) 두고 인라인 스타일은 쓰지 않는다.
- **자동 업데이트**: 설치본에서만, 로그인한 서버의 `toHttpBase(server)/app/`을 `setFeedURL`로 정한다. `electron-builder.yml`의 `publish`(generic, 자리 주소)는 `latest.yml`을 만들기 위한 것이다. 시작할 때와 6시간마다 확인, 다 받으면 모든 창의 상태 줄에 [다시 시작]. 확인 실패는 조용히 넘어간다.
- **버전 고정**: 출시 1주가 넘은 최신 패치(2026-11-24 기준): `electron` 45.3.3(11-16), `electron-builder` 26.18.1, `electron-updater` 6.8.12(둘 다 10-26). 엠마가 설치했던 45.4.1(11-19)은 1주가 되지 않아 내렸다.
- **아이콘**: `scripts/make-icon.mjs`가 의존성 없이 256×256 PNG(파란 둥근 사각형에 흰 E)를 만들고, electron-builder가 이것으로 `.ico`를 만든다.
- **배포**: `deploy.yml`에 `changes`·`desktop`(windows-latest)·`publish-desktop`, `desktop-test.yml`(ubuntu·windows, `ELECTRON_SKIP_BINARY_DOWNLOAD`). 올리는 쪽은 `upload-artifact@v6`(저장소의 다른 곳과 같음)과 짝인 `download-artifact@v7`. `deploy.sh`는 compose up 전에 `dist/app`을 만들고, nginx는 `/app/`을 `/cli/`처럼 내보낸다.
- **이 PC에서 겪은 것**: (1) npm 12가 설치 스크립트를 막아 `npm install`이 Electron 실행 파일을 받지 않았다. `node node_modules/electron/install.js`로 받았다(Actions의 Node 24 npm은 그대로 받음). (2) VS Code 안의 셸에는 `ELECTRON_RUN_AS_NODE=1`이 있어 Electron이 Node로 돌았다(`does not provide an export named 'BrowserWindow'`). 스모크는 그 변수를 지우고 돌린다.
- **확인한 것**: 데스크톱 테스트 19개(bridge-ui 3, controller 7, markdown 6, recent 2, 가짜 파일 1). Windows에서 스모크: 창 로드(`SMOKE_OK start`), 실제 서버 연결(chat 145·146), 화면 확인(승인 카드의 승인 버튼 → `y`, 도구 줄·코드 블록·중첩 목록·실제 결과 줄, 상태 줄이 입력 칸 아래), 답 한 번(chat 147, "1+1은?" → `2`가 말풍선 하나로). 로컬에서 `npm run dist -- -c.extraMetadata.version=0.1.999`로 설치 파일·blockmap·`latest.yml`을 만들고, 설치본(`win-unpacked/Emma.exe`)의 app.asar에 앱 코드·cli 복사본(30개)·electron-updater가 들어가고 테스트·스크립트는 빠진 것과 스모크 통과를 확인했다.
- **확인하지 못한 것**: Actions의 빌드·올리기(`production` 배포 때 처음 돎), 설치 파일로 설치·제거, 자동 업데이트 왕복, SmartScreen, Mac 개발 실행. 서버에 확인용 대화 145·146(빈 대화)과 147("1+1은?")이 남았다.

## 패키지를 역할 폴더로 나눔 (2026-11-24)

근거: 사용자 요청(자바 파일을 클래스·인터페이스·레포지토리 등 종류별 폴더로). 범위는 app 전체, 방식은 기능 패키지 안의 역할 폴더(사용자 선택). 구조는 상세 설계서 4.2.

- **규칙**: 기능 패키지(chat, mcp, orchestrator …) 안에 `entity`·`repository`·`controller`·`handler`·`security`·`config`·`tool`·`service`·`dto`·`exception`·`support`를 둔다. 기능 구분은 그대로 두었다(계층을 최상위로 모으지 않음). `class`·`interface`는 Java 예약어라 폴더(패키지) 이름으로 쓸 수 없어 역할 이름을 썼다.
  - 인터페이스: 레포지토리는 `repository`에, 나머지(`ModelStrategy`, `ModelCallListener`, `LoopCallbacks`, `RunObserver`, `ToolApprover`, `AgentTool`)는 기능의 계약이라 기능 폴더 바로 아래에 둔다.
  - `service`는 기능의 일을 하는 빈(레지스트리·잠금 포함), `support`는 도우미(판정기·코덱·시계·문구)다. 빈인지보다 하는 일로 나눴다: `MessageJsonCodec`·`McpTaskCodec`·`RequestClocks`·`TimeProvider`는 빈이지만 `support`. Redis 접근은 `SeqGenerator`까지 `repository`. MCP 서버의 도구 정의(`McpTools`)는 MCP 호출의 진입점이라 `controller`(모델이 부르는 `tool`과 구분). 인증 필터·인터셉터는 `security`, WebSocket 처리기는 `handler`.
  - `McpTask`는 작업 하나의 상태를 가진 실행 객체이고 `McpTaskService`·`McpTaskRegistry`와 package-private로 엮여 있어 `service`에 함께 두었다.
  - 나누지 않은 것: 이미 한 역할만 있는 `config`, `ws/protocol`(메시지 record), `model/openai`·`springai`(`ModelStrategy` 구현), `tool/ssh`(도구 1개). 도구 묶음 `tool/file`은 도구를 그 폴더에 두고 나머지만 `service`·`support`로 뺐다(`tool/file/tool`이 되지 않게).
- **public으로 바꾼 것 (main 57곳)**: 다른 폴더에서 쓰게 된 타입·멤버만 바꿨다. 대부분 MCP 작업 엔진(`McpTask`와 그 안의 record, `McpTaskSpec`, `AutoApproveRules`, `McpTaskCodec`, `McpTaskService.RunOptions`, `McpTools.TaskRequest`, `Schedule`의 변경 메서드)다. public이 된 record는 compact 생성자도 public이어야 해서 함께 바꿨다. public이 된 `McpTaskCodec.CURSOR`는 javadoc이 주석의 `<tool_calls 개수>`를 HTML로 읽어 실패해서 `{@code}`로 감쌌다.
- **시험**: 시험은 시험하는 클래스의 패키지로 옮겼다(시험 이름이 클래스 이름으로 시작하면 그 클래스를 따름. 예: `AgentLoopContinueTest` → `orchestrator.service`). 통합 시험은 기능 폴더에 두되, package-private 시험용 메서드(`ScheduleService.tick`, `McpTaskRegistry.sessionId`, `MessageService.window`)를 부르는 것은 main 코드를 넓히지 않도록 그 클래스의 패키지로 옮겼다(`McpHostIntegrationTest`·`McpScheduleIntegrationTest`·`MessageHistoryIntegrationTest`). `McpServerIntegrationTest.TOKEN`은 public으로 했다(시험 코드).
- **바뀌지 않는 것**: 클래스 이름과 Spring 빈 이름(클래스 이름 기준), 설정, DB·Redis에 저장하는 값(클래스 이름을 저장하는 직렬화가 없음). 컴포넌트·엔티티·레포지토리·설정 속성 검색은 `AgentApplication`의 패키지 아래 전체라 옮긴 클래스도 그대로 찾는다. 바뀌는 것은 logger 이름(패키지 포함)이다.
- **확인한 것**: 이 PC(Windows, JDK 22)에서 컴파일, 서버 단위 테스트 442개(옮기기 전과 결과가 같음: Docker가 필요한 154개와 Windows에서 안 되는 3개만 실패), javadoc(모든 `{@link}`가 풀림), 상세 설계서 4.2의 트리와 실제 파일 위치 대조. Spring 문맥을 띄우는 통합 테스트는 Docker가 없어 돌리지 못해 CI에서 확인해야 한다.
