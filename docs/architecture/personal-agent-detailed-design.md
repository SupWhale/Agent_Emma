# 개인 에이전트 상세 설계서 (구현용)

> 이 문서는 코드 에이전트가 읽고 그대로 구현할 수 있도록 작성한 상세 설계서입니다.
> 기본 설계서(`personal-agent-design.md`)와 내용이 다를 경우 **이 문서를 우선**합니다.
>
> 문서 전체 목록은 [문서 지도](../README.md)에 있습니다.
>
> **이후 확장 (2026-11-18 기준)**: 이 문서 이후 기능은 확장 설계서에 있습니다. 이 문서와 다르면 확장 설계서와 [IMPLEMENTATION_NOTES.md](IMPLEMENTATION_NOTES.md)가 우선합니다.
> - CLI 로컬 에이전트: [cli-local-agent-design.md](../design/cli-local-agent-design.md)
> - 대화 목록·이어가기, MCP 서버: [chat-history-mcp-design.md](../design/chat-history-mcp-design.md)
> - 모델 응답 스트리밍·실시간 표시: [model-streaming-design.md](../design/model-streaming-design.md)
> - MCP 작업의 PC 지정(작업 호스트, `pa host`): [mcp-host-design.md](../design/mcp-host-design.md)
> - MCP 운영 피드백 반영(승인 전 미리 확인, 미리 승인, `retry`, `commands`, `stop_when`): [06_엠마_피드백.md](../feedback/06_엠마_피드백.md), [09_엠마_피드백_2_개선안.md](../feedback/09_엠마_피드백_2_개선안.md)
> - 승인 안전장치(금지 명령·위험 경고, `pa`의 항상 허용, 승인 대기 시간을 제한 시간에서 빼기): [approval-safety-design.md](../design/approval-safety-design.md)
> - 도구 결과 보강(잘린 셸 출력 저장, `file_read` 이어 읽기, `file_write` 덮어쓰기 전 읽기 확인, `file_edit` 공백 허용 맞추기, JSON 검사): [tool-results-design.md](../design/tool-results-design.md). 11.5의 파일 도구 결과·오류는 이 문서가 우선합니다
> - 장기 기억(`memory`, DB `memory_entry`), 스킬(`.agents/skills`, `skill_view`), 지난 대화 검색(`chat_search`·`chat_read`), 세션 시작 때 고정하는 프롬프트: [memory-skills-design.md](../design/memory-skills-design.md). 1.3의 "장기 기억(벡터 DB)"은 벡터 검색만 여전히 범위 밖입니다
> - 컨텍스트에서 뺀 대화의 기록, MCP 대기 작업의 재시작 후 이어 실행과 `idempotency_key`, worker의 `context`·`tasks`, `run_task`의 `tools`(도구 집합), 실행 중 끼워 넣기(`chat.steer`): [loop-control-design.md](../design/loop-control-design.md)
> - `pa`의 백그라운드 명령(`shell_exec`의 `yield_sec`, `process` 도구, `process.exited` 알림), 예약 작업(MCP `schedule_task`, DB `schedule`), `run_task`의 `server`(원격 서버에서 `commands`): [background-schedule-design.md](../design/background-schedule-design.md)
> - `pa`를 서버에서 설치하고 자동 업데이트(`/cli/`): [cli-auto-update-design.md](../design/cli-auto-update-design.md)
> - Windows 데스크톱 앱(Electron, `desktop/`): 폴더를 열고 창에서 대화·승인, 서버의 `/app/`에서 설치·자동 업데이트: [desktop-app-design.md](../design/desktop-app-design.md)
> - MCP 운영 피드백 3차(`file_edit`의 `insert_after`·`insert_before`, 코드만 적은 답 되묻기, `retry` 사유 유지, `run_task`의 `thinking`): [10_엠마_피드백_데스크톱앱.md](../feedback/10_엠마_피드백_데스크톱앱.md) 8장
>
> 1장(범위), 3·4장(구성·세션별 기능 배치·저장소·패키지), 5장(설정), 7·8장(MySQL·Redis), 13장(프로토콜 요약), 17~19장(Docker·프롬프트·웹)은 2026-11-18 코드에 맞췄습니다. 나머지 장(6, 9~12, 14~16, 20~22)은 처음 구현 기준이며, 그 뒤 바뀐 부분은 장 첫머리의 **이후 변경**에 요약하고 확장 설계서를 가리킵니다.

## 0. 구현 에이전트 지침

- 이 문서의 **20. 구현 순서**에 따라 Phase 단위로 구현하고, 각 Phase의 완료 기준(테스트)을 통과한 뒤 다음 Phase로 진행합니다.
- 이 문서에 정의된 클래스명, 패키지, 설정 키, 오류 코드, 프로토콜 메시지 형식을 임의로 바꾸지 않습니다.
- 이 문서에 없는 결정이 필요하면 가장 단순한 방식을 택하고, `docs/architecture/IMPLEMENTATION_NOTES.md`에 결정 내용과 이유를 기록합니다.
- 라이브러리 API가 이 문서의 예시와 다르면(특히 Spring AI 2.0), 공식 레퍼런스를 기준으로 구현하고 차이를 `docs/architecture/IMPLEMENTATION_NOTES.md`에 기록합니다.
- 비밀값(토큰, SSH 키, DB 비밀번호)은 코드와 저장소에 넣지 않고 환경 변수와 마운트 파일로만 주입합니다.

---

## 1. 개요와 범위

### 1.1 개요

로컬 LLM(llama.cpp) 기반의 단일 사용자용 개인 에이전트입니다.
클라이언트는 WebSocket으로 서버와 통신하고, 서버의 Orchestrator가 에이전트 루프를 직접 제어합니다.
모델이 도구 호출을 요청하면 Tool을 실행하거나 Worker(분리된 하위 에이전트)에 위임하고, 결과를 다시 모델에 전달하는 과정을 텍스트 응답이 나올 때까지 반복합니다.

### 1.2 구현 범위

- WebSocket 기반 채팅 (세션 시작, 메시지 송신, 응답 수신, 상태 알림)
- Orchestrator 에이전트 루프 (최대 반복, 요청 타임아웃)
- Tool: 파일 목록·읽기·쓰기·수정, SSH 명령 실행
- 위험 도구 실행 전 사용자 승인 (WebSocket)
- Worker: `worker_file`, `worker_server` 2종
- MySQL 대화 저장, Redis 세션·워커 호출·오케스트레이터 상태 관리
- 서버 재시작 시 복구, 실패·타임아웃 처리
- 최소 기능의 웹 클라이언트 (정적 HTML/JS)
- Docker Compose 기반 배포

이후 확장 설계서로 더한 범위:

- 2026-10: CLI `pa`(내 PC에서 파일·셸 도구 실행), 대화 목록·이어가기, MCP 서버와 작업 호스트(`pa host`), 모델 응답 스트리밍.
- 2026-11-18: 승인 안전장치(금지 명령·위험 경고, `pa`의 항상 허용, 승인 대기 시간을 제한 시간에서 빼기), 도구 결과 보강(잘린 셸 출력 저장, 이어 읽기, 덮어쓰기 전 읽기 확인, 공백 허용 수정, 구문 검사), 장기 기억·스킬·지난 대화 검색, 루프 보강(뺀 대화 기록, MCP 대기 작업의 재시작 후 이어 실행·중복 방지, worker 묶음, 도구 집합, 실행 중 끼워 넣기), `pa`의 백그라운드 명령, 예약 작업.

### 1.3 범위 외

- 토큰 단위 스트리밍 응답 (이후 추가: model-streaming-design.md, `LLAMA_STREAM`으로 켬)
- 다중 사용자, 회원 가입, 권한 체계 (단일 사용자 + 정적 토큰 인증만 구현)
- 서버 다중 인스턴스 확장, Redis Streams 기반 작업 분배
- Worker의 별도 컨테이너 분리
- 장기 기억(벡터 DB), MCP 연동, 모니터링 대시보드 (MCP 서버는 이후 추가: chat-history-mcp-design.md. 장기 기억은 DB의 짧은 목록으로 이후 추가: memory-skills-design.md. 벡터 검색은 여전히 범위 밖)

---

## 2. 기술 스택과 버전

| 구분 | 기술 | 버전 / 비고 |
|---|---|---|
| 언어 | Java | 21 (LTS) |
| 빌드 | Gradle (Groovy DSL) | Wrapper 포함 |
| 프레임워크 | Spring Boot | 4.1.x |
| LLM 연동 | Spring AI | 2.0.x (Spring Boot 4 필수) |
| JSON | Jackson 3 | Spring Boot 4 기본값, 패키지 `tools.jackson.databind` |
| DB | MySQL | 8.4 |
| DB 마이그레이션 | Flyway | Spring Boot 관리 버전 |
| ORM | Spring Data JPA (Hibernate) | Spring Boot 관리 버전 |
| 캐시 | Redis | 7.4, Spring Data Redis (Lettuce) |
| WebSocket | Spring WebSocket | Raw WebSocket (STOMP 미사용) |
| SSH | `com.github.mwiede:jsch` | 최신 안정 버전 |
| 테스트 | JUnit 5, Testcontainers | MySQL, Redis 컨테이너 |
| 모델 서버 | llama.cpp `llama-server` | CUDA 이미지 |
| 웹 서버 | nginx | 1.27, 정적 파일 + WebSocket·MCP 프록시 |
| MCP 서버 | Spring AI `spring-ai-starter-mcp-server-webmvc` | Stateless, `/mcp` (chat-history-mcp-design.md 4장) |
| CLI | Node.js | 22 이상, 외부 의존성 없음 (cli-local-agent-design.md 6장) |

- 프로젝트는 start.spring.io에서 다음 의존성으로 생성합니다: Spring Web, WebSocket, Spring Data JPA, Spring Data Redis, Flyway Migration, MySQL Driver, Validation, Spring Boot Actuator, Testcontainers, OpenAI (Spring AI).
- Lombok은 사용하지 않습니다. DTO와 값 객체는 `record`로 작성합니다.
- `spring.threads.virtual.enabled=true`로 가상 스레드를 사용합니다.

---

## 3. 시스템 구성

### 3.1 컨테이너

| 서비스 | 이미지 | 역할 | 외부 노출 |
|---|---|---|---|
| web | nginx:1.27 | 웹 클라이언트 정적 파일과 `pa` 묶음(`/cli/`) 제공, `/ws/`·`/mcp` 경로를 app으로 프록시 | 8088 → 80 (Tailscale IP와 127.0.0.1에만) |
| app | 직접 빌드 | Spring Boot (WebSocket, Orchestrator, Worker, Tool, MCP 서버와 작업 대기열, 예약 작업 실행기, 기억·스킬) | 없음 (내부 9000) |
| llama | ghcr.io/ggml-org/llama.cpp:server-cuda | 모델 추론 서버 (OpenAI 호환 API) | 없음 (내부 8080) |
| redis | redis:7.4 | 세션, 워커 호출, 오케스트레이터 상태, MCP 작업·요청·대기 목록·중복 방지 키, seq 카운터 | 없음 |
| mysql | mysql:8.4 | 대화, 장기 기억(`memory_entry`), 예약 작업(`schedule`) 영속 저장 | 없음 |

- Orchestrator와 Worker는 같은 app 컨테이너 안에서 실행합니다. Worker 위임은 메서드 호출입니다.
- 외부에는 web의 8088 포트만 노출합니다.
- 서버 작업 공간(`./workspace`)에는 서버 스킬(`.agents/skills/`)과 잘린 `ssh_exec` 출력(`.pa/out/`)도 둡니다(memory-skills-design.md 5장, tool-results-design.md 3장).
- 클라이언트는 세 종류입니다: 웹, CLI `pa`(도구를 내 PC에서 실행, `pa host`로 MCP 작업 대행), 다른 AI 에이전트(MCP).

### 3.2 구성도

```mermaid
flowchart LR
    Browser["Browser"] -->|HTTP / WebSocket :8088| Web["web (nginx)"]
    CLI["pa (내 PC)<br/>파일·셸·백그라운드 명령<br/>.agents/skills, .pa/out"] -->|WebSocket| Web
    Host["pa host (내 PC)"] -->|WebSocket| Web
    Agent["다른 AI 에이전트<br/>(Claude Code 등)"] -->|MCP :8088/mcp| Web
    Web -->|/ws/ · /mcp 프록시| App["app (Spring Boot)<br/>MCP 작업 대기열 · 예약 실행기"]
    App --> Llama["llama (llama-server)"]
    App --> Redis[("redis")]
    App --> MySQL[("mysql<br/>대화·기억·예약")]
    App --> WS["/workspace (볼륨)<br/>.agents/skills, .pa/out"]
    App -->|SSH| Remote["원격 서버"]
```

- `pa`와 `pa host`의 파일·셸 도구는 서버가 WebSocket으로 `tool.execute`를 보내 내 PC에서 실행합니다(cli-local-agent-design.md, mcp-host-design.md).
- 셸 명령의 금지(`BLOCKED`)는 실제로 실행하는 쪽이 판정합니다: `shell_exec`는 `pa`, `ssh_exec`는 app(approval-safety-design.md 2장).

### 3.3 세션 종류와 기능 배치

세션은 WebSocket 연결 하나(웹 탭, `pa` 실행) 또는 MCP 작업 하나입니다. 세션 종류(`ClientInfo`)가 시스템 프롬프트, 도구와 실행 위치(`SessionToolsResolver`), 승인 받을 곳(`ToolApprover`)을 정합니다. 기억·스킬 목록은 세션을 시작할 때 한 번 만들어(`PromptSnapshots`) 그 세션의 모든 요청에 같은 글자로 붙입니다(llama-server 프롬프트 캐시 유지, memory-skills-design.md 3장).

| 세션 | 프롬프트 | 프롬프트에 붙는 목록 | 도구 (실행 위치) | 승인 | 제한 시간 |
|---|---|---|---|---|---|
| 웹 채팅 | `main-system.md` | 기억 + 서버 스킬 | 서버: `file_*`, `ssh_exec`, `memory`, `chat_search`·`chat_read`, `skill_view` + worker 2종 | 사용자 (웹 승인 창) | 요청 10분 |
| `pa` | `main-cli.md` | 기억 + PC 스킬 + 서버 스킬 (같은 이름은 PC 우선) | PC: `file_*`, `file_search`, `shell_exec`, `process` / 서버: `ssh_exec`, `memory`, `chat_*`, `skill_view` + worker 2종 (worker 안의 파일 도구도 PC) | PC 앞의 사람: PC 도구는 `pa`가 직접(`[y/n/w/a]`, 항상 허용, `--auto`), 서버 도구는 `tool.approval_request` | 요청 10분 |
| MCP 작업 (서버 작업 공간) | `main-mcp.md` | 기억 + 서버 스킬 | 서버 도구 전부, `run_task`의 `tools`로 고름 | 요청자(`respond_approval`) 또는 미리 승인(`approve_*`) | 작업 30분 |
| MCP 작업 (작업 호스트) | `main-mcp-host.md` | 기억 + 호스트 스킬 + 서버 스킬 | 호스트 PC: `pa host`가 선언한 도구 / 서버: 파일 도구 외 서버 도구. `tools`와의 교집합 | `--approve caller`면 요청자, `local`이면 PC 앞의 사람. PC의 항상 허용 목록이면 묻지 않음 | 작업 30분 |
| `run_task`의 `commands` | 모델 없음 | - | `client`면 그 PC의 `shell_exec`, `server`면 `ssh_exec`로 차례로 실행 | 지정한 명령은 승인된 것으로 봄 | 작업 30분 |
| 예약 작업 | MCP 작업과 같음 | MCP 작업과 같음 | MCP 작업과 같음 | 요청자가 없음: 미리 승인한 범위가 아니면 바로 거절 (`pa host --approve local`이면 PC 앞의 사람) | 작업 30분 |

- 금지 명령은 어떤 승인 방식에서도 실행하지 않고, 제한 시간에는 승인을 기다린 시간을 넣지 않습니다(`RequestClocks`, approval-safety-design.md 5장).
- `skill_view`는 그 세션에 스킬이 있을 때만 있습니다.

### 3.4 요청 한 건의 흐름 (웹·`pa`)

1. `AgentWebSocketHandler`가 `chat.send`를 받아 `RunningSessions`로 중복 요청(`BUSY`)을 막고, `agentExecutor`에서 실행하며 `RequestClocks.await`로 요청 제한 시간을 잽니다. 실행 중에 온 `chat.steer`는 그 세션의 대기열에 넣습니다.
2. `OrchestratorService.handle`이 이력(`MessageService.loadHistory`)을 읽고, 세션 프롬프트 + 스냅샷과 세션 도구로 `LoopSpec`을 만듭니다.
3. `AgentLoop`는 단계마다 끼워 넣은 말을 사용자 메시지로 넣고 → `ContextFitter`로 컨텍스트에 맞추고(뺀 대화는 요청·도구 한 줄로 남김) → `ModelRouter`로 모델을 부르고(스트리밍이면 `LiveRelay`가 `chat.delta`) → 도구 호출을 차례로 `ToolDispatcher`에 넘깁니다.
4. `ToolDispatcher`는 worker면 `WorkerService`(같은 루프 엔진, `context`·`tasks`), 서버 도구면 미리 확인(`preview`: 금지 명령, 위험 경고, `NOT_READ`, diff) → 위험 도구면 `ToolApprover`의 승인(그동안 시계 멈춤) → `ToolExecutor`, PC 도구면 `ClientToolGateway`가 `tool.execute`(작업 호스트는 먼저 `tool.check`)를 보냅니다.
5. `REJECTED`·`BLOCKED`가 나오면 같은 응답의 나머지는 `SKIPPED`이고 도구 없이 보고하게 하고 끝냅니다. 완료형 변경 답인데 성공한 변경 도구가 없으면 한 번 되묻습니다(`ChangeClaimDetector`). 도구 호출 없이 "다음에 할 일"만 말했거나 빈 답·해석하지 못한 도구 호출만 냈으면 끝내지 않고 다시 묻습니다(`NextActionDetector`, 요청당 3번). 대화형 `pa`에서 코드를 답에만 적고 파일에 쓰지 않았으면 한 번 되묻습니다(`CodeAnswerDetector`).
6. 메시지는 단계마다 MySQL에 저장하고, 답은 `chat.reply`와 실제 결과(`ToolActivity`: 도구 수, 변경, 실패)로 보냅니다.

MCP 작업은 `McpTaskService`가 작업 대기열에서 같은 `OrchestratorService`로 실행하고(`commands`는 모델 없이 차례로), 호출자는 `get_task`·`respond_approval`로 결과와 승인 요청을 받습니다.

### 3.5 요청 없이 도는 작업

| 작업 | 위치 | 계기 | 결과 |
|---|---|---|---|
| MCP 작업 실행 | app `McpTaskService` | `run_task`, 예약. 동시 실행 한도를 넘으면 대기(`agent:mcp_queue`). 서버가 시작되면 대기 중이던 작업을 다시 넣음 | 작업 상태(Redis), 대화(MySQL) |
| 예약 작업 | app `ScheduleService` | 30초마다 `schedule.next_run_dt` 확인. 10분 넘게 늦으면 `missed` | MCP 작업으로 실행, 결과는 예약 대화에 알림(NOTICE)과 `chat.notice` |
| 백그라운드 명령 | `pa`(PC) | `shell_exec`의 `yield_sec`가 지남 | `process`로 확인. 끝나면 `process.exited` → 그 대화에 알림 |
| 복구 | app `RecoveryRunner` | 서버 시작 | 남은 worker 호출을 FAILED로 정리 |

알림(NOTICE)은 대화 이력 화면에만 보이고 모델에는 보내지 않습니다(`ChatNotifier`).

---

## 4. 저장소 및 프로젝트 구조

### 4.1 저장소 레이아웃

```text
personal-agent/
├─ app/                       # Spring Boot 프로젝트
├─ web/                       # 웹 클라이언트 (index.html, app.js, style.css)
├─ cli/                       # CLI pa (Node.js, bin/pa.js, src/, test/. 구조는 cli-local-agent-design.md 6.1)
├─ desktop/                   # Windows 데스크톱 앱 (Electron. app/의 main·controller·bridge-ui·renderer, cli/src를 app/cli/로 복사해 씀. desktop-app-design.md 2.2)
├─ docker/
│  └─ nginx.conf
├─ scripts/
│  ├─ deploy.sh               # GitHub Actions가 SSH로 실행 (배포 가이드 6장)
│  ├─ pack-cli.sh             # 배포한 cli/를 dist/cli/pa.tgz로 묶음 (pa 자동 업데이트, cli-auto-update-design.md)
│  ├─ boot-start.sh           # 부팅 시 WEB_BIND_ADDRESS를 기다려 compose up
│  └─ systemd/personal-agent.service
├─ .github/workflows/
│  ├─ deploy.yml              # production push → 앱 테스트 → 배포
│  ├─ cli-test.yml            # cli/** 변경 시 ubuntu·macos·windows
│  └─ desktop-test.yml        # desktop/**·cli/src/** 변경 시 ubuntu·windows (deploy.yml이 앱 설치 파일도 빌드·올림)
├─ models/                    # GGUF 모델 (git 제외)
├─ workspace/                 # 파일 도구 작업 공간 (git 제외): .agents/skills/ 서버 스킬, .pa/out/ 잘린 ssh_exec 출력
├─ logs/                      # 앱 로그 app.log (git 제외)
├─ dist/cli/                  # 배포 때 만드는 pa 묶음 pa.tgz·version.json, web이 /cli/로 내보냄 (git 제외)
├─ dist/app/                  # 데스크톱 앱 설치 파일·latest.yml (Actions의 publish-desktop이 올림), web이 /app/으로 내보냄 (git 제외)
├─ secrets/
│  └─ ssh/                    # id_ed25519, known_hosts (git 제외)
├─ docs/                      # 문서 (지도: docs/README.md)
│  ├─ guides/                 # 사용 가이드, 배포 가이드
│  ├─ architecture/           # 이 설계서, IMPLEMENTATION_NOTES.md
│  ├─ design/                 # 기능별 확장 설계서
│  ├─ feedback/               # MCP 운영 피드백과 개선안, 실제 작업 지시문
│  └─ research/               # 다른 에이전트 플랫폼 조사
├─ docker-compose.yml
├─ docker-compose.dev.yml     # 개발용 MySQL·Redis
├─ .env.example
└─ .gitignore                 # models/, workspace/, logs/, secrets/, .env 포함
```

### 4.2 패키지 구조 (`app/src/main/java/com/personalagent`)

기능 패키지 안을 역할 폴더로 나눕니다: `entity`(JPA 엔티티), `repository`(JPA·Redis 접근), `controller`(HTTP·MCP 진입점), `handler`(WebSocket), `security`(토큰 확인), `config`, `tool`(모델이 부르는 도구), `service`(기능의 일을 하는 빈), `dto`(record·enum), `exception`, `support`(도우미). 기능의 인터페이스(`ModelStrategy`, `AgentTool`, `LoopCallbacks` 등)는 기능 폴더 바로 아래에 둡니다. 한 역할만 있는 패키지(`config`, `ws/protocol`, `model/openai`·`springai`, `tool/ssh`)는 나누지 않고, 도구 묶음 `tool/file`의 도구는 그 폴더에 둡니다. 시험은 시험하는 클래스와 같은 패키지에 둡니다(package-private 메서드를 쓰므로).

```text
com.personalagent
├─ AgentApplication.java
├─ common/
│  ├─ exception/
│  │  ├─ ErrorCode.java               # 클라이언트 오류 코드 enum
│  │  └─ AgentException.java          # ErrorCode를 가진 런타임 예외
│  └─ support/
│     ├─ TimeProvider.java            # 현재 시각 제공 (테스트 대체용)
│     └─ RequestClock.java / RequestClocks.java   # 승인 대기 동안 멈추는 제한 시간 시계 (approval-safety-design.md 5장)
├─ config/
│  ├─ AgentProperties.java            # @ConfigurationProperties("agent")
│  ├─ ExecutorConfig.java             # agentExecutor, toolExecutor, workerExecutor
│  ├─ JsonConfig.java                 # ObjectMapper 빈
│  └─ WebSocketConfig.java
├─ model/
│  ├─ ModelStrategy.java              # 전략 인터페이스
│  ├─ ModelCallListener.java          # 모델 호출 진행 알림 (model-streaming-design.md)
│  ├─ dto/
│  │  ├─ AgentMessage.java            # 내부 메시지 타입
│  │  ├─ Role.java                    # USER / ASSISTANT / TOOL / NOTICE
│  │  ├─ ToolCallRequest.java / ToolDefinition.java / ModelReply.java
│  │  └─ ModelProgress.java           # 모델 호출 1회의 진행 상황
│  ├─ service/
│  │  └─ ModelRouter.java             # 이름 기반 전략 선택 + 재시도 + 동시 호출 제한
│  ├─ exception/
│  │  ├─ ModelUnavailableException.java
│  │  └─ ModelTimeoutException.java / ModelOutputLimitException.java / ContextExceededException.java
│  ├─ support/
│  │  └─ ToolCallMarkup.java / ToolCallMarkupStream.java   # 답변에 텍스트로 나온 도구 호출 문법 제거
│  ├─ openai/
│  │  ├─ OpenAiStreamingModelStrategy.java   # 스트리밍 어댑터 (LLAMA_STREAM=true)
│  │  ├─ StreamAccumulator.java
│  │  └─ OpenAiCompat.java
│  └─ springai/
│     └─ SpringAiOpenAiModelStrategy.java   # Spring AI 어댑터 (Spring AI 타입은 이 패키지 밖으로 노출 금지)
├─ orchestrator/
│  ├─ LoopCallbacks.java              # 메인/워커가 루프 동작을 다르게 처리하기 위한 콜백
│  ├─ RunObserver.java                # 진행 상황·실시간 답변을 받는 쪽 (ToolActivity, McpTask)
│  ├─ ToolApprover.java               # 승인 받을 곳: 웹·CLI는 사용자, MCP 작업은 맡긴 에이전트
│  ├─ service/
│  │  ├─ OrchestratorService.java     # 요청 1건 처리 진입점
│  │  ├─ AgentLoop.java               # 메인/워커 공용 루프 엔진
│  │  ├─ ToolDispatcher.java          # 도구/워커 분기, 승인, 실행 (서버 또는 클라이언트)
│  │  ├─ ApprovalService.java
│  │  ├─ SessionToolsResolver.java    # 클라이언트 종류별 도구 목록과 실행 위치
│  │  ├─ PromptSnapshots.java         # 세션 시작 때 고정하는 기억·스킬 목록 (memory-skills-design.md 3장)
│  │  ├─ ContextFitter.java           # 모델 컨텍스트에 맞게 이력 줄이기, 뺀 대화의 한 줄 기록
│  │  ├─ ChatLocks.java               # 대화 단위 처리 잠금
│  │  ├─ RunningSessions.java         # 세션별 실행 중 여부, 요청 취소, 끼워 넣은 메시지(chat.steer) 대기열 (메모리)
│  │  └─ RecoveryRunner.java          # 서버 시작 시 복구
│  ├─ dto/
│  │  ├─ LoopSpec.java / LoopResult.java
│  │  ├─ AgentStatus.java             # THINKING / TOOL_RUNNING / WORKER_RUNNING / WAITING_APPROVAL
│  │  ├─ DispatchContext.java
│  │  ├─ ApprovalDecision.java        # 승인 결과 (거절 이유, MCP retry면 고쳐서 다시)
│  │  ├─ SessionContext.java / ClientInfo.java   # 세션 정보, 클라이언트 종류 (web / cli / mcp)
│  │  ├─ SessionTools.java            # 세션에서 쓸 수 있는 도구와 실행 위치
│  │  └─ ToolFilter.java              # run_task의 tools로 고른 도구·worker (loop-control-design.md 5장)
│  ├─ exception/
│  │  └─ LoopLimitException.java / CommandFailedException.java
│  └─ support/
│     ├─ ChangeClaimDetector.java     # 실행하지 않은 변경을 했다고 답하면 되묻기
│     ├─ NextActionDetector.java      # "다음에 할 일"만 말하고 도구 없이 끝난 답 가려내기
│     ├─ CodeAnswerDetector.java      # 파일에 쓸 코드를 답에만 적은 답 가려내기 (대화형 pa)
│     └─ LiveRelay.java / ProgressThrottle.java   # 진행 상황·실시간 답변 전달
├─ tool/
│  ├─ AgentTool.java                  # 도구 인터페이스
│  ├─ service/
│  │  ├─ ToolRegistry.java
│  │  ├─ ToolExecutor.java            # 타임아웃·실패 처리 실행기
│  │  └─ ChangeTools.java
│  ├─ dto/
│  │  ├─ ToolContext.java
│  │  ├─ ToolPreview.java             # 승인 전 미리 확인
│  │  └─ ShellResult.java
│  ├─ exception/
│  │  └─ ToolFailureException.java    # 도구가 오류 코드를 지정해 실패할 때 사용
│  ├─ support/
│  │  ├─ ToolErrors.java
│  │  ├─ ToolArgs.java                # 인자 추출
│  │  ├─ TextDiff.java / TextLimit.java / OutputBuffer.java
│  │  ├─ CommandRisk.java             # ssh_exec 명령의 금지·위험 경고 (approval-safety-design.md 3장, pa의 risk.js와 같은 규칙)
│  │  ├─ OutputSpill.java             # 잘린 셸 출력을 .pa/out/에 저장 (tool-results-design.md 3장)
│  │  └─ SyntaxCheck.java             # 쓰기 전후 JSON 구문 검사 (tool-results-design.md 4.3)
│  ├─ file/
│  │  ├─ FileListTool.java / FileReadTool.java / FileWriteTool.java / FileEditTool.java
│  │  ├─ service/
│  │  │  ├─ WorkspacePathResolver.java
│  │  │  └─ ReadTracker.java          # 세션별로 전체를 읽은 파일 (덮어쓰기 전 확인, NOT_READ)
│  │  └─ support/
│  │     ├─ EditMatch.java            # old_str 맞추기 (공백 허용, pa의 editmatch.js와 같은 규칙)
│  │     └─ FileWindow.java           # file_read 이어 읽기 (pa의 readwindow.js와 같은 규칙)
│  ├─ ssh/
│  │  └─ SshExecTool.java
│  └─ client/                         # CLI·작업 호스트에서 실행하는 도구 (cli-local-agent-design.md 5장)
│     ├─ service/
│     │  ├─ ClientToolCatalog.java
│     │  └─ ClientToolGateway.java    # tool.execute 보내고 tool.result 기다림
│     └─ dto/
│        └─ ClientToolSpec.java
├─ worker/
│  ├─ service/
│  │  └─ WorkerRegistry.java / WorkerService.java
│  └─ dto/
│     └─ WorkerDefinition.java
├─ chat/
│  ├─ entity/                         # JPA 엔티티
│  │  └─ Chat.java / ChatMessage.java
│  ├─ repository/
│  │  └─ ChatRepository.java / ChatMessageRepository.java
│  ├─ service/
│  │  ├─ ChatService.java             # 대화 생성·조회·목록
│  │  └─ MessageService.java          # 메시지 저장·이력 조회(보정, 윈도우)
│  ├─ dto/
│  │  ├─ ChatListQuery.java / ChatListResult.java / ChatSummary.java
│  │  └─ HistoryItem.java / DetailedHistoryItem.java   # 이어가기 화면용 이력, MCP 감독용 상세 이력
│  ├─ tool/
│  │  └─ ChatSearchTool.java / ChatReadTool.java   # 지난 대화 찾기·읽기 도구 (memory-skills-design.md 6장)
│  └─ support/
│     └─ MessageJsonCodec.java        # AgentMessage ↔ json_text 변환
├─ memory/                            # 장기 기억 (memory-skills-design.md 4장)
│  ├─ entity/
│  │  └─ MemoryEntry.java             # memory_entry 표
│  ├─ repository/
│  │  └─ MemoryEntryRepository.java
│  ├─ service/
│  │  └─ MemoryService.java           # 상한·내용 검사, 프롬프트에 붙일 글자
│  └─ tool/
│     └─ MemoryTool.java              # memory 도구 (위험 도구)
├─ skill/                             # 스킬 (memory-skills-design.md 5장)
│  ├─ dto/
│  │  └─ Skill.java / SkillSource.java   # 해석한 스킬, SKILL.md 원문 (서버 작업 공간 또는 pa가 보낸 것)
│  ├─ service/
│  │  └─ SkillCatalog.java            # 읽기·머리말 해석·합치기 (PC 우선, 목록 상한)
│  └─ tool/
│     └─ SkillViewTool.java           # skill_view 도구
├─ redis/
│  ├─ repository/
│  │  ├─ ChatSessionRepository.java
│  │  ├─ WorkerCallRepository.java
│  │  ├─ OrchestratorRepository.java
│  │  ├─ McpTaskRepository.java       # MCP 작업 상태, 원래 요청·대기 목록, idempotency_key
│  │  └─ SeqGenerator.java
│  ├─ dto/
│  │  └─ ChatSession.java
│  └─ support/
│     └─ RedisKeys.java
├─ mcp/                               # MCP 서버 (chat-history-mcp-design.md 4장, mcp-host-design.md 4.4)
│  ├─ config/
│  │  └─ McpConfig.java
│  ├─ security/
│  │  └─ McpAuthFilter.java
│  ├─ controller/
│  │  └─ McpTools.java                # run_task, get_task, respond_approval, cancel_task, list_chats, get_chat_history, list_clients,
│  │                                  # schedule_task, list_schedules, delete_schedule
│  ├─ service/
│  │  ├─ McpTaskService.java / McpTask.java / McpTaskRegistry.java
│  │  ├─ McpApprovalGateway.java      # 요청자 승인, 예약 작업은 미리 승인한 것만
│  │  └─ ScheduleService.java         # 예약 작업 (background-schedule-design.md 3장)
│  ├─ entity/
│  │  └─ Schedule.java
│  ├─ repository/
│  │  └─ ScheduleRepository.java
│  ├─ dto/
│  │  ├─ McpTaskSpec.java             # run_task 요청 (재시작 후 대기 작업 이어 실행, 예약의 spec_json)
│  │  ├─ AutoApproveRules.java        # run_task의 approve_commands·approve_paths
│  │  └─ McpTaskStatus.java
│  └─ support/
│     └─ McpTaskCodec.java            # 작업 상태 변환 (메모리 → Redis 해시 → 도구 응답)
├─ host/                              # 작업 호스트 pa host (mcp-host-design.md 4.2)
│  ├─ service/
│  │  └─ HostRegistry.java
│  └─ dto/
│     └─ HostInfo.java
└─ ws/
   ├─ handler/
   │  └─ AgentWebSocketHandler.java
   ├─ security/
   │  └─ TokenHandshakeInterceptor.java
   ├─ service/
   │  ├─ WsSessionRegistry.java       # sessionId ↔ WebSocketSession 매핑
   │  ├─ WsSender.java                # 서버 → 클라이언트 메시지 전송
   │  └─ ChatNotifier.java            # 백그라운드 명령 끝·예약 결과 알림(NOTICE) 저장과 chat.notice
   ├─ support/
   │  └─ ToolActivity.java            # chat.reply의 실제 결과 (tool_count·changes·tool_errors)
   └─ protocol/                       # 수신·송신 메시지 record
```

리소스:

```text
app/src/main/resources/
├─ application.yml
├─ db/migration/
│  ├─ V1__init.sql
│  ├─ V2__chat_client.sql             # chat.client_type, workspace_name (cli-local-agent-design.md 5.7)
│  ├─ V3__chat_list.sql               # chat.title, workspace_key (chat-history-mcp-design.md 3.1)
│  ├─ V4__memory.sql                  # memory_entry (memory-skills-design.md 4.1)
│  └─ V5__schedule.sql                # schedule (background-schedule-design.md 3.3)
├─ lua/add_worker.lua
├─ lua/remove_worker.lua
└─ prompts/
   ├─ main-system.md                  # 웹 채팅
   ├─ main-cli.md                     # CLI pa
   ├─ main-mcp.md                     # MCP 작업 (서버 작업 공간)
   ├─ main-mcp-host.md                # MCP 작업 (작업 호스트)
   ├─ worker-file.md
   └─ worker-server.md
```

---

## 5. 설정

### 5.1 application.yml

```yaml
server:
  port: 9000

spring:
  application:
    name: personal-agent
  threads:
    virtual:
      enabled: true
  datasource:
    url: jdbc:mysql://${MYSQL_HOST:mysql}:3306/${MYSQL_DATABASE:agent}?useSSL=false&allowPublicKeyRetrieval=true&characterEncoding=UTF-8&serverTimezone=Asia/Seoul
    username: ${MYSQL_USER}
    password: ${MYSQL_PASSWORD}
  jpa:
    open-in-view: false
    hibernate:
      ddl-auto: validate
  flyway:
    enabled: true
  data:
    redis:
      host: ${REDIS_HOST:redis}
      port: 6379
  # 모델은 agent.models 설정으로 직접 생성하므로 Spring AI 모델 자동 구성을 끈다
  ai:
    model:
      chat: none
      embedding: none
      image: none
      moderation: none
      audio:
        speech: none
        transcription: none
    # 다른 AI 에이전트가 MCP 클라이언트로 접속해 작업을 맡기는 서버 (/mcp, Stateless)
    mcp:
      server:
        name: personal-agent
        version: 0.1.0
        protocol: STATELESS
        type: SYNC
        instructions: "…"   # MCP 클라이언트에 주는 사용 안내 (전문은 application.yml)
        capabilities:
          tool: true
          resource: false
          prompt: false
          completion: false
        streamable-http:
          mcp-endpoint: /mcp

agent:
  orchestrator-id: ${ORCHESTRATOR_ID:orch-1}
  agent-id: main
  auth:
    user-id: ${AGENT_USER_ID:owner}
    # 기본값을 빈 문자열로 두어 환경 변수 누락 시 검증(@NotBlank)으로 시작을 실패시킨다
    token: ${AGENT_ACCESS_TOKEN:}
  default-model: local
  models:
    - name: local
      base-url: ${LLAMA_BASE_URL:http://llama:8080}
      model: ${LLAMA_MODEL:gemma-4-26b-a4b}
      # 샘플링 기본값은 모델 배포처(Gemma 4) 권장값. .env로 조정 (도구 작업 안정성 비교 등)
      temperature: ${LLAMA_TEMPERATURE:1.0}
      top-p: ${LLAMA_TOP_P:0.95}
      top-k: ${LLAMA_TOP_K:64}
      # llama-server의 -c와 같은 값 (docker-compose가 같은 LLAMA_CTX_SIZE를 사용)
      context-size: ${LLAMA_CTX_SIZE:32768}
      # true면 응답을 스트리밍으로 받아 진행 상황·답변을 실시간으로 보여 준다 (docs/design/model-streaming-design.md)
      stream: ${LLAMA_STREAM:false}
      # 응답 1건의 최대 토큰. context-size × (1 - history.budget-ratio) 이하 (32k면 13107)
      max-output-tokens: ${LLAMA_MAX_OUTPUT_TOKENS:8192}
  prompts:
    main: classpath:prompts/main-system.md
    cli: classpath:prompts/main-cli.md
    mcp: classpath:prompts/main-mcp.md
    mcp-host: classpath:prompts/main-mcp-host.md
  loop:
    max-steps: 10
    request-timeout: 30m
  model-call:
    max-retries: 2
    backoff: 1s
    # 비스트리밍(stream: false): 모델 응답 하나를 기다리는 시간. 약 22 tok/s 기준 300초면 6천 토큰 남짓
    read-timeout: ${MODEL_READ_TIMEOUT:300s}
    # 스트리밍(stream: true): 청크 사이 최대 간격 (첫 청크 전 프롬프트 처리 포함). 응답 전체 시간은 제한하지 않음
    idle-timeout: ${MODEL_IDLE_TIMEOUT:180s}
    # 동시에 보내는 모델 호출 수 (llama-server --parallel과 같게). 나머지는 앱 안에서 기다린다
    max-concurrent: ${MODEL_MAX_CONCURRENT:1}
  history:
    max-messages: 100
    budget-ratio: 0.6
    trim-target-ratio: 0.45
  approval:
    timeout: 60s
  # MCP 서버(/mcp)로 받은 작업. 토큰이 비어 있으면 /mcp 요청을 모두 거부한다
  mcp:
    token: ${MCP_ACCESS_TOKEN:}
    allowed-origins: []          # Origin 헤더가 있는 요청은 이 목록에 있을 때만 허용
    approval-mode: caller        # caller: 호출한 에이전트가 승인 / deny: 위험 도구 전부 거절
    auto-approve-tools: []       # 승인 없이 실행할 위험 도구 (예: [file_write])
    approval-timeout: 10m        # 승인 대기 최대 시간. 지나면 거절
    task-timeout: 30m            # 작업 전체 제한 시간 (승인 대기 포함)
    max-steps: 20                # MCP 작업의 기본 반복 한도(모델 호출 단계). run_task의 max_steps로 바꿈
    max-steps-limit: 50          # run_task의 max_steps 상한
    read-only-auto-approve: true # 작업 호스트가 읽기 전용으로 판정한 셸 명령은 승인 없이 (run_task approve_read_only가 켜져 있을 때)
    max-concurrent-tasks: 1
    max-queued-tasks: 10
    default-wait: 50s            # run_task·get_task·respond_approval이 결과를 기다리는 기본 시간
    max-wait: 55s
    task-ttl: 24h                # 끝난 작업 결과 보관 기간
  session:
    ttl: 30m
  worker-call:
    ttl-after-finish: 24h
  tools:
    max-output-chars: 8000
    workspace-root: /workspace
    file:
      timeout: 10s
      max-read-bytes: 1048576
    ssh:
      timeout: 60s
      known-hosts: /run/secrets/ssh/known_hosts
      hosts:
        home-server:
          hostname: ${SSH_HOME_HOST:192.168.0.10}
          port: 22
          username: ${SSH_HOME_USER:ubuntu}
          private-key: /run/secrets/ssh/id_ed25519
  client-tools:
    response-grace: 10s
    approval-timeout: 5m
    file-timeout: 15s
    search-timeout: 30s
    shell-timeout: 120s          # shell_exec 기본 제한 시간 (timeout_sec를 주지 않을 때)
    shell-max-timeout: 20m       # shell_exec의 timeout_sec로 늘릴 수 있는 최대 시간
  # Map 키에 '_'가 있으면 Spring 바인딩 시 제거되므로 대괄호 표기를 사용한다
  workers:
    "[worker_file]":
      description: "여러 단계의 파일 탐색·읽기·수정 작업을 위임받아 수행하는 하위 에이전트"
      system-prompt: classpath:prompts/worker-file.md
      tools: [file_list, file_read, file_write, file_edit]
      max-steps: 15
      timeout: 3m
    "[worker_server]":
      description: "원격 서버 점검·조작 작업을 위임받아 수행하는 하위 에이전트"
      system-prompt: classpath:prompts/worker-server.md
      tools: [ssh_exec, file_read]
      max-steps: 10
      timeout: 5m

# LOG_FILE을 주면 콘솔과 함께 파일에도 남긴다 (docker-compose: /logs/app.log → 서버의 ./logs).
# 컨테이너를 새로 만들면(배포) docker logs는 사라지므로, 지난 로그는 이 파일로 본다.
logging:
  file:
    name: ${LOG_FILE:}
  logback:
    rollingpolicy:
      max-file-size: 20MB       # 넘으면 app.log.<날짜>.<번호>.gz로 압축해 넘김
      max-history: 14           # 14일 지난 파일은 지움
      total-size-cap: 1GB       # 지난 파일 전체 상한
```

- 모델은 `agent.models` 설정으로 직접 생성하므로, Spring AI의 모델 자동 구성은 `spring.ai.model.*: none`으로 끕니다.
- `agent.workers`의 키는 `"[worker_file]"`처럼 대괄호로 씁니다. Map 키의 `_`는 Spring 바인딩에서 빠지기 때문입니다.
- 이후 더한 설정의 설명: `prompts.cli`·`client-tools`는 cli-local-agent-design.md 4장, `mcp`는 chat-history-mcp-design.md 4장과 mcp-host-design.md, `models[].stream`·`max-output-tokens`·`model-call.idle-timeout`·`max-concurrent`는 model-streaming-design.md 5장, `logging`은 배포 가이드 9.1.
- 위 파일에 없고 코드 기본값만 있는 설정: `agent.mcp.toolsets`(`run_task`의 `tools`에 쓰는 묶음. 없으면 `read-only`·`code`·`server`, loop-control-design.md 5장). 2026-11-18 기능의 한도(기억 1,000·2,000자, 스킬 목록 1,500자·세션당 50개, 예약 확인 30초·늦으면 10분 뒤 건너뜀, 출력 저장 7일·50개 등)는 설정이 아니라 코드 상수이며 값은 각 확장 설계서에 있습니다.
- `AgentProperties`는 `@ConfigurationProperties("agent")` + `@Validated` record로 작성하고, 필수값 누락 시 애플리케이션 시작을 실패시킵니다.
- 시작 시 검증 규칙
  - 모든 worker 이름은 `worker_`로 시작해야 합니다.
  - worker 이름과 tool 이름은 겹칠 수 없습니다.
  - worker의 `tools` 목록에 있는 이름은 모두 등록된 tool이어야 합니다.
  - 모든 worker의 `timeout`은 `loop.request-timeout`보다 작아야 합니다.

### 5.2 환경 변수 (.env.example)

```dotenv
AGENT_ACCESS_TOKEN=change-me
# MCP(/mcp) 토큰: 다른 AI 에이전트(Claude Code 등)가 엠마에게 작업을 맡길 때 사용. 비우면 MCP 꺼짐
# 웹 토큰과 다른 값으로 만듦: openssl rand -hex 32
MCP_ACCESS_TOKEN=
AGENT_USER_ID=owner
ORCHESTRATOR_ID=orch-1

MYSQL_DATABASE=agent
MYSQL_USER=agent
MYSQL_PASSWORD=change-me
MYSQL_ROOT_PASSWORD=change-me

LLAMA_MODEL=gemma-4-26b-a4b
LLAMA_MODEL_FILE=gemma-4-26B-A4B-it-UD-Q4_K_M.gguf
# 모델 컨텍스트 크기(토큰). llama-server -c와 앱의 이력 예산에 함께 쓰임. VRAM 여유를 보고 조정
LLAMA_CTX_SIZE=32768
# llama-server 추가 옵션 (예: KV 캐시 압축 -ctk q8_0 -ctv q8_0)
LLAMA_EXTRA_ARGS=
# 샘플링 (기본: Gemma 4 권장값 1.0 / 0.95 / 64). 도구 작업 안정성을 위해 temperature를 낮춰 비교해 볼 수 있음
LLAMA_TEMPERATURE=1.0
LLAMA_TOP_P=0.95
LLAMA_TOP_K=64
# 스트리밍: 응답을 만들어지는 대로 받아 진행 상황·답변을 실시간 표시. false면 응답이 끝날 때까지 기다림
LLAMA_STREAM=false
# 응답 1건의 최대 토큰 (넘으면 모델에게 나눠서 하라고 한 번 되묻고, 또 넘으면 MODEL_OUTPUT_LIMIT). LLAMA_CTX_SIZE × 0.4 이하
LLAMA_MAX_OUTPUT_TOKENS=8192
# 스트리밍일 때 청크 사이 최대 간격 (첫 청크 전 프롬프트 처리 포함). 넘으면 MODEL_TIMEOUT
MODEL_IDLE_TIMEOUT=180s
# 스트리밍이 아닐 때 응답 하나를 기다리는 시간 (긴 파일 작성 등). 넘으면 MODEL_TIMEOUT, 재시도하지 않음
MODEL_READ_TIMEOUT=300s
# 동시에 보내는 모델 호출 수 (llama-server --parallel과 같게)
MODEL_MAX_CONCURRENT=1

SSH_HOME_HOST=192.168.0.10
SSH_HOME_USER=ubuntu

TZ=Asia/Seoul

# 웹(8088)을 열 주소: 서버의 Tailscale IP (tailscale ip -4). 비어 있으면 docker compose가 실행되지 않음
WEB_BIND_ADDRESS=
```

---

## 6. 내부 도메인 타입

에이전트 루프와 저장 계층은 Spring AI 타입이 아닌 아래 내부 타입만 사용합니다. Spring AI 타입은 `model.springai` 패키지 안에서만 사용합니다. (Spring AI 버전 변경의 영향을 어댑터 한 곳으로 제한하기 위함)

```java
/** NOTICE: 요청 없이 생긴 알림(백그라운드 명령의 끝, 예약 작업 결과). 이력 화면에만 보이고 모델에는 보내지 않음 (background-schedule-design.md 2.3·3.5) */
public enum Role { USER, ASSISTANT, TOOL, NOTICE }

/** 모델이 요청한 도구 호출. argumentsJson은 모델이 생성한 원본 JSON 문자열 */
public record ToolCallRequest(String id, String name, String argumentsJson) {}

/** 모델에 전달하는 도구 정의. inputSchemaJson은 JSON Schema 문자열 */
public record ToolDefinition(String name, String description, String inputSchemaJson) {}

/** 모델 응답 1건. toolCalls가 비어 있으면 텍스트 응답 */
public record ModelReply(String text, List<ToolCallRequest> toolCalls) {
    public boolean hasToolCalls() { return toolCalls != null && !toolCalls.isEmpty(); }
}

/** 대화 메시지 1건 */
public record AgentMessage(
        Role role,
        String text,                       // USER, ASSISTANT 텍스트 (ASSISTANT는 null 가능)
        List<ToolCallRequest> toolCalls,   // ASSISTANT 전용, 없으면 빈 목록
        String toolCallId,                 // TOOL 전용
        String toolName,                   // TOOL 전용
        String result                      // TOOL: 도구 결과 또는 ToolErrors JSON, NOTICE: {"files": [...]} 또는 null
) {
    public static AgentMessage user(String text) { ... }
    public static AgentMessage assistant(String text, List<ToolCallRequest> toolCalls) { ... }
    public static AgentMessage tool(String toolCallId, String toolName, String result) { ... }
    public static AgentMessage notice(String text, String filesJson) { ... }
}
```

---

## 7. 데이터 계층: MySQL

### 7.1 마이그레이션 (`db/migration/V1__init.sql`)

```sql
CREATE TABLE chat (
    pid        BIGINT AUTO_INCREMENT PRIMARY KEY,
    dt_up      DATETIME,
    create_dt  DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
    user_id    VARCHAR(50) NOT NULL,
    INDEX idx_chat_user (user_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;

CREATE TABLE chat_message (
    pid        BIGINT AUTO_INCREMENT PRIMARY KEY,
    mpid       BIGINT NOT NULL,
    seq        INT NOT NULL,
    role       VARCHAR(20) NOT NULL,
    sender_id  VARCHAR(50),
    json_text  JSON NOT NULL,
    create_dt  DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    UNIQUE KEY uk_chat_seq (mpid, seq),
    CONSTRAINT fk_chat_message_chat FOREIGN KEY (mpid) REFERENCES chat (pid)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;
```

이후 마이그레이션:

| 파일 | 내용 | 설계 |
|---|---|---|
| `V2__chat_client.sql` | `chat.client_type`(web·cli·mcp), `chat.workspace_name` | cli-local-agent-design.md 5.7 |
| `V3__chat_list.sql` | `chat.title`, `chat.workspace_key`, 인덱스 `idx_chat_user_updated (user_id, dt_up)`, 기존 대화 제목 백필 | chat-history-mcp-design.md 3.1 |
| `V4__memory.sql` | 표 `memory_entry`(`user_id`, `target`: user·memory, `content` 300자), 인덱스 `idx_memory_user_target (user_id, target, pid)` | memory-skills-design.md 4.1 |
| `V5__schedule.sql` | 표 `schedule`(`name`, `cron`, `spec_json`: `McpTaskSpec`, `notify`, `enabled`, `chat_id`, 다음·최근 실행), 유일 키 `uk_schedule_user_name (user_id, name)` | background-schedule-design.md 3.3 |

대화 검색(`chat_search`, `chat.list`·`list_chats`의 `query`)은 색인 없이 사용자·엠마 메시지 본문의 낱말 부분 일치로 찾습니다(memory-skills-design.md 2장).

### 7.2 엔티티

- `Chat`: `pid`(Long, IDENTITY), `dtUp`(LocalDateTime), `createDt`(LocalDateTime, insertable=false, updatable=false), `userId`(String), `clientType`, `workspaceName`(V2), `title`, `workspaceKey`(V3)
- `ChatMessage`: `pid`, `mpid`(Long, 연관관계 매핑 없이 값으로 보관), `seq`(int), `role`(Role, `@Enumerated(STRING)`), `senderId`, `jsonText`(String, `@Column(columnDefinition = "json")`), `createDt`(insertable=false, updatable=false)
- `MemoryEntry`(`memory` 패키지, V4), `Schedule`(`mcp` 패키지, V5): 표의 열 그대로. 리포지토리는 `MemoryEntryRepository.findByUserIdAndTargetOrderByPidAsc`, `ScheduleRepository.findByUserIdAndName`·`findByUserIdOrderByNameAsc`

### 7.3 리포지토리

```java
public interface ChatRepository extends JpaRepository<Chat, Long> {
    Optional<Chat> findByPidAndUserId(Long pid, String userId);
}

public interface ChatMessageRepository extends JpaRepository<ChatMessage, Long> {
    List<ChatMessage> findByMpidOrderBySeqAsc(Long mpid);

    /** 최근 메시지를 seq 역순으로 limit개까지 (7.5 loadHistory) */
    List<ChatMessage> findByMpidOrderBySeqDesc(Long mpid, Limit limit);

    /** 대화별 메시지 수 (대화 목록). 결과 행은 [mpid, count] */
    @Query("select m.mpid, count(m) from ChatMessage m where m.mpid in :mpids group by m.mpid")
    List<Object[]> countByMpids(@Param("mpids") Collection<Long> mpids);

    @Query("select max(m.seq) from ChatMessage m where m.mpid = :mpid")
    Optional<Integer> findMaxSeq(@Param("mpid") Long mpid);
}
```

### 7.4 json_text 형식

| role | sender_id | json_text |
|---|---|---|
| USER | user_id | `{"text": "..."}` |
| ASSISTANT | agent_id | `{"text": "..." 또는 null, "tool_calls": [{"id": "...", "name": "...", "arguments": "<원본 JSON 문자열>"}]}` |
| TOOL | 도구 또는 워커 이름 | `{"tool_call_id": "...", "name": "...", "result": "..."}` |
| NOTICE | agent_id | `{"text": "..."}` |

- `tool_calls`는 도구 호출이 없으면 빈 배열로 저장합니다.
- `arguments`는 모델이 생성한 원본 문자열을 그대로 저장합니다. (잘못된 JSON이어도 저장 가능해야 하므로 문자열로 보관)
- 변환은 `MessageJsonCodec`이 담당합니다.

### 7.5 MessageService

```java
public class MessageService {
    /** 메시지 1건 저장: SeqGenerator로 seq 발급 → insert → chat.dt_up 갱신. 메서드 단위 트랜잭션 */
    public AgentMessage append(Long chatId, AgentMessage message, String senderId);

    /** 모델에 전달할 이력 조회 */
    public List<AgentMessage> loadHistory(Long chatId);
}
```

`loadHistory` 처리 순서:

1. `findByMpidOrderBySeqDesc`로 최근 `max-messages + 1`개만 읽어 seq 순으로 뒤집습니다. 그 안에 USER와 ASSISTANT가 모두 있으면 2·3단계 결과가 전체를 읽은 것과 같으므로 그대로 쓰고, 하나라도 없을 때만 `findByMpidOrderBySeqAsc`로 전체를 읽습니다(2026-10-26, 긴 대화에서 요청마다 전체를 읽던 것을 줄임). NOTICE는 모델에 보내지 않으므로 이때 뺍니다.
2. **중단된 도구 호출 보정**: 마지막 ASSISTANT 메시지가 tool_calls를 가지고 있고, 그 뒤에 각 tool_call id에 대응하는 TOOL 메시지가 없으면, 누락된 id마다 `ToolErrors.of("INTERRUPTED", "서버 재시작 또는 요청 중단으로 실행이 완료되지 않았습니다")`를 result로 하는 TOOL 메시지를 `append`로 저장하고 목록 끝에 추가합니다. 보정은 마지막 ASSISTANT 메시지에만 적용합니다. (메시지는 순차 저장되므로 누락은 끝부분에서만 발생합니다)
3. **윈도우 적용**: 메시지 수가 `agent.history.max-messages`를 넘으면 최근 N개만 남기되, 시작 위치를 앞에서부터 첫 번째 USER 메시지로 옮깁니다. (ASSISTANT의 tool_calls와 TOOL 결과가 분리되지 않도록) 실제로 모델에 보내는 분량은 10.2의 컨텍스트 맞추기(`ContextFitter`)가 토큰 기준으로 다시 줄입니다.
4. `AgentMessage`의 가변 `ArrayList`로 반환합니다. (루프에서 메시지를 추가하므로)

---

## 8. 데이터 계층: Redis

### 8.1 키 규칙

| 키 | 자료구조 | 내용 | TTL |
|---|---|---|---|
| `agent:session:{session_id}` | Hash | chat_session | `agent.session.ttl` (활동 시마다 연장) |
| `agent:worker_call:{call_id}` | Hash | worker_call | 시작 시 없음, 완료(DONE / FAILED) 시 `agent.worker-call.ttl-after-finish` |
| `agent:orchestrator:{orchestrator_id}` | Hash | orchestrator | 없음 |
| `agent:chat:{chat_id}:seq` | String | chat_message seq 카운터 | 없음 |
| `agent:mcp_task:{task_id}` | Hash | MCP 작업 상태·결과·`tool_calls` (chat-history-mcp-design.md 4장) | 끝나면 `agent.mcp.task-ttl`, 그 전에는 `task-timeout` + `task-ttl` |
| `agent:mcp_task_spec:{task_id}` | String | 원래 `run_task` 요청 JSON(`McpTaskSpec`). 재시작 후 대기 작업을 다시 만들 때 씀 | `task-timeout` + `task-ttl` |
| `agent:mcp_queue` | List | 대기 중인 `task_id` (넣은 순서). 실행을 시작하거나 취소되면 뺌 | 없음 |
| `agent:mcp_task_key:{key}` | String | `run_task`의 `idempotency_key` → `task_id` (`SETNX`) | `task-timeout` + `task-ttl` |

MCP 대기 작업 이어 실행과 중복 방지는 loop-control-design.md 3장을 따릅니다.

- 키 생성은 `RedisKeys`의 정적 메서드로만 합니다.
- 일시 값은 ISO-8601 문자열(`OffsetDateTime`, Asia/Seoul)로 저장합니다.
- 모든 접근은 `StringRedisTemplate`을 사용합니다.

### 8.2 chat_session

| 필드 | 설명 |
|---|---|
| session_id | 세션 식별자 (UUID) |
| chat_id | 매핑된 대화 (MySQL chat.pid) |
| created_dt | 생성일시 |
| user_id | 사용자 ID |
| model | 사용 모델 이름 (`agent.models[].name`) |
| agent_id | 에이전트 ID (`agent.agent-id`) |
| updated_dt | 최종 수정일시 |

```java
public class ChatSessionRepository {
    void create(ChatSession session);          // HSET 전체 필드 + EXPIRE
    Optional<ChatSession> find(String sessionId);  // HGETALL, 비어 있으면 empty
    void touch(String sessionId);              // HSET updated_dt + EXPIRE
}
```

### 8.3 worker_call

| 필드 | 설명 |
|---|---|
| call_id | 호출 단위 고유 식별자 (UUID) |
| worker_id | Worker 이름 (예: worker_file) |
| status | RUNNING / DONE / FAILED |
| order_type | 호출 유형. 현재는 `DELEGATE`만 사용 (동기 위임) |
| session_id | 소속 세션 |
| created_dt | 생성일시 |
| updated_dt | 최종 수정일시 |
| job | 위임된 작업 내용 (task) |
| job_used_time | 작업 소요 시간 (ms) |
| error_message | 실패 사유 (FAILED일 때만) |

```java
public class WorkerCallRepository {
    void start(String callId, String workerId, String sessionId, String job);  // status=RUNNING, order_type=DELEGATE
    void finish(String callId, long usedMs);                                   // status=DONE + EXPIRE
    void markFailed(String callId, String reason, long usedMs);                // status=FAILED + EXPIRE
}
```

### 8.4 orchestrator

| 필드 | 설명 |
|---|---|
| orchestrator_id | 오케스트레이터 식별자 (`agent.orchestrator-id`) |
| workers_id | 진행 중인 워커 호출의 call_id 목록 (JSON 문자열) |
| used_time | 누적 요청 처리 시간 (ms) |

```java
public class OrchestratorRepository {
    void ensureExists();                    // HSETNX workers_id "[]", HSETNX used_time 0
    void addCallId(String callId);          // add_worker.lua
    void removeCallId(String callId);       // remove_worker.lua
    List<String> getRunningCallIds();       // HGET workers_id → JSON 파싱 ("{}"도 빈 목록으로 처리)
    void addUsedTime(long ms);              // HINCRBY used_time
}
```

`workers_id`의 추가·제거는 반드시 Lua 스크립트로만 수행합니다.

```lua
-- lua/add_worker.lua
local raw = redis.call('HGET', KEYS[1], 'workers_id')
local list = (raw and raw ~= '') and cjson.decode(raw) or {}
table.insert(list, ARGV[1])
redis.call('HSET', KEYS[1], 'workers_id', cjson.encode(list))
return #list
```

```lua
-- lua/remove_worker.lua
local raw = redis.call('HGET', KEYS[1], 'workers_id')
if not raw or raw == '' then return 0 end

local result = {}
for _, id in ipairs(cjson.decode(raw)) do
    if id ~= ARGV[1] then table.insert(result, id) end
end

-- cjson은 빈 테이블을 '{}'로 인코딩하므로 빈 목록은 '[]'로 직접 저장
if #result == 0 then
    redis.call('HSET', KEYS[1], 'workers_id', '[]')
else
    redis.call('HSET', KEYS[1], 'workers_id', cjson.encode(result))
end
return #result
```

```java
private static final RedisScript<Long> ADD_WORKER =
        RedisScript.of(new ClassPathResource("lua/add_worker.lua"), Long.class);
private static final RedisScript<Long> REMOVE_WORKER =
        RedisScript.of(new ClassPathResource("lua/remove_worker.lua"), Long.class);
```

### 8.5 SeqGenerator

```java
public int nextSeq(Long chatId) {
    String key = RedisKeys.chatSeq(chatId);
    if (Boolean.FALSE.equals(redis.hasKey(key))) {
        int maxSeq = chatMessageRepository.findMaxSeq(chatId).orElse(0);
        redis.opsForValue().setIfAbsent(key, String.valueOf(maxSeq));   // SETNX
    }
    return redis.opsForValue().increment(key).intValue();
}
```

- Redis 데이터 유실로 카운터가 사라져도 MySQL의 최대 seq부터 이어서 발급하여 `uk_chat_seq` 중복을 방지합니다.

---

## 9. 모델 계층

### 9.1 ModelStrategy (전략 패턴)

```java
public interface ModelStrategy {
    String name();   // agent.models[].name
    ModelReply call(String systemPrompt, List<AgentMessage> history, List<ToolDefinition> tools);
}
```

- 연결 실패, 연결 타임아웃, 5xx 응답은 `ModelUnavailableException`으로 변환합니다.
- 읽기 타임아웃은 `ModelTimeoutException`(`ModelUnavailableException`의 하위 클래스, 클라이언트 `MODEL_TIMEOUT`), 출력 한도 초과(`finish_reason=length`)는 `ModelOutputLimitException`으로 변환합니다.
- 그 외 오류는 `AgentException(ErrorCode.INTERNAL_ERROR)`로 변환합니다.
- 진행 알림을 받는 `call(…, ModelCallListener)`가 추가되었습니다. 스트리밍 어댑터(`OpenAiStreamingModelStrategy`)가 쓰며, 자세한 내용은 model-streaming-design.md 4.2~4.4.

### 9.2 ModelRouter

```java
public class ModelRouter {
    // agent.models 설정 항목마다 SpringAiOpenAiModelStrategy를 생성해 name → strategy 맵으로 보관
    public ModelReply call(String modelName, String systemPrompt,
                           List<AgentMessage> history, List<ToolDefinition> tools);
}
```

- 등록되지 않은 모델 이름이면 `AgentException(ErrorCode.MODEL_NOT_FOUND)`
- `ModelUnavailableException` 발생 시 `agent.model-call.max-retries`만큼 재시도하며, 재시도 간격은 `backoff × 시도 횟수`입니다. (1초, 2초)
- 재시도 후에도 실패하면 `ModelUnavailableException`을 그대로 던집니다.
- 재시도 대기 중 인터럽트되면 즉시 중단합니다.
- `ModelTimeoutException`은 재시도하지 않습니다(같은 요청은 같은 길이의 응답을 다시 만듦).
- 동시에 보내는 모델 호출 수를 `agent.model-call.max-concurrent`로 제한하고, 넘으면 앱 안에서 기다립니다(model-streaming-design.md 4.5).
- 모델별 `stream: true`면 `SpringAiOpenAiModelStrategy` 대신 `OpenAiStreamingModelStrategy`를 씁니다.

### 9.3 SpringAiOpenAiModelStrategy 구현 요구사항

Spring AI 2.0은 1.x 대비 API 변경(옵션 builder 필수, 불변 옵션 등)이 있으므로 **구현 전 Spring AI 2.0 공식 레퍼런스의 OpenAI Chat, Tool Calling 문서를 확인**합니다.

필수 동작:

1. `base-url`, `model`, `temperature`, `read-timeout`으로 OpenAI 호환 ChatModel을 프로그래밍 방식으로 생성합니다. (`base-url`에 `/v1`을 붙이지 않습니다)
2. 도구 정의는 모델에 전달하되, **Spring AI가 도구를 실행하지 않도록** 설정합니다. (1.x 기준: `internalToolExecutionEnabled(false)`)
3. 도구 정의는 이름, 설명, JSON Schema만 가진 "정의 전용" 객체로 전달합니다. 실행 메서드가 필요한 타입이면 호출 시 `UnsupportedOperationException`을 던지도록 구현합니다.
4. 메시지 변환

| 내부 타입 | Spring AI 메시지 (1.x 명칭 기준) |
|---|---|
| systemPrompt | SystemMessage |
| USER | UserMessage |
| ASSISTANT | AssistantMessage (text + tool calls) |
| TOOL | ToolResponseMessage (id, name, result). 연속된 TOOL 메시지는 하나의 ToolResponseMessage로 묶음 |

5. 응답에서 텍스트와 도구 호출 목록(id, name, arguments 원본 문자열)을 추출해 `ModelReply`로 반환합니다.

### 9.4 llama-server 요구사항

- 실행 옵션에 `--jinja`를 반드시 포함합니다. (모델 채팅 템플릿 적용, 도구 호출 동작에 필요)
- 3060 + 1660 구성 기준 실행 옵션은 17장 docker-compose를 따릅니다.

---

## 10. 에이전트 루프

> **이후 변경 (2026-11-18)**: 흐름 요약은 3.4.
> - 메인 도구 목록(`LoopSpec.tools`)은 세션 종류와 `run_task`의 `tools`로 정합니다(`SessionToolsResolver`, `ToolFilter`, loop-control-design.md 5장). 시스템 프롬프트 끝에 세션 시작 때 고정한 기억·스킬 목록을 붙입니다(`PromptSnapshots`, memory-skills-design.md 3장).
> - `BLOCKED`(금지 명령)도 `REJECTED`처럼 남은 호출을 `SKIPPED`로 하고 도구 없이 보고하게 합니다(approval-safety-design.md 2장).
> - 단계마다 모델을 부르기 전에 끼워 넣은 말(`chat.steer`)을 사용자 메시지로 넣고, 도구 없이 끝내려 할 때 말이 남아 있으면 한 단계 더 합니다(`LoopCallbacks.takeSteers`, loop-control-design.md 6장).
> - `ContextFitter`가 오래된 대화를 빼면 요청 앞부분과 쓴 도구를 남은 첫 사용자 메시지 앞에 한 줄로 남기고, 현재 요청의 첫 사용자 메시지는 줄이지 않습니다(loop-control-design.md 2장).
> - 요청 제한 시간은 `RequestClocks`로 재고 승인을 기다리는 동안 멈춥니다(approval-safety-design.md 5장).

### 10.1 타입

```java
public record LoopSpec(String modelName, String systemPrompt,
                       List<ToolDefinition> tools, int maxSteps) {}

public record LoopResult(Status status, String text) {
    public enum Status { COMPLETED, LIMIT_EXCEEDED }
}

public interface LoopCallbacks {
    void onMessage(AgentMessage message);            // 메인: MySQL 저장 / 워커: 무시
    String dispatch(ToolCallRequest call);            // 예외를 던지지 않고 결과 문자열 반환
    void onStatus(AgentStatus status, String detail); // 클라이언트 상태 알림
}
```

### 10.2 AgentLoop.run

메인 Orchestrator와 Worker가 같은 루프 엔진을 사용합니다.

```java
public LoopResult run(LoopSpec spec, List<AgentMessage> history, LoopCallbacks cb) {
    for (int step = 0; step < spec.maxSteps(); step++) {
        checkInterrupted();                                   // 인터럽트 상태면 AgentException(REQUEST_TIMEOUT)으로 즉시 종료
        cb.onStatus(AgentStatus.THINKING, null);

        ModelReply reply = modelRouter.call(spec.modelName(), spec.systemPrompt(),
                                            history, spec.tools());
        List<ToolCallRequest> calls = normalizeIds(reply.toolCalls());
        AgentMessage assistant = AgentMessage.assistant(reply.text(), calls);
        cb.onMessage(assistant);
        history.add(assistant);

        if (calls.isEmpty()) {
            return new LoopResult(COMPLETED, nullToEmpty(reply.text()));
        }

        for (ToolCallRequest call : calls) {                  // 순차 실행
            String result = truncate(cb.dispatch(call));
            AgentMessage tool = AgentMessage.tool(call.id(), call.name(), result);
            cb.onMessage(tool);
            history.add(tool);
            checkInterrupted();
        }
    }
    return new LoopResult(LIMIT_EXCEEDED, null);
}
```

- **컨텍스트 맞추기**: 모델 호출 직전에 `ContextFitter.fit`으로 이력 사본을 만들어 보냅니다. 추정 토큰(시스템 프롬프트·도구 정의 포함)이 `context-size × budget-ratio`를 넘으면 `context-size × trim-target-ratio`까지 줄입니다: 이전 대화의 도구 결과를 대화 단위로 생략 → 오래된 대화 제거 → 현재 요청의 이전 단계 도구 결과 생략 → 최근 도구 결과 자르기. 원본 이력(DB·루프의 history)은 바꾸지 않습니다.
- 모델 서버가 컨텍스트 초과(HTTP 400 `exceed_context_size_error`)로 거부하면 예산을 절반으로 줄여 한 번 다시 시도하고, 그래도 거부하면 `AgentException(CONTEXT_EXCEEDED)`.
- **거절 후 처리**: 도구 결과가 `REJECTED`이면 같은 응답의 나머지 도구 호출은 실행하지 않고 `SKIPPED`로 기록한 뒤, 도구 목록 없이 한 번 더 모델을 호출해 결과를 보고하게 하고 루프를 끝냅니다(빈 답이면 기본 안내문). 다른 도구로 같은 목적을 우회하는 것을 막고, 사용자가 다음 요청으로 방향을 정하게 합니다. 실측 근거는 IMPLEMENTATION_NOTES 참고.
- **완료 보고 검증**: 최종 답변이 "수정했습니다" 같은 완료형 변경 표현을 담고(`ChangeClaimDetector`), 변경 도구를 쓸 수 있었는데 이번 요청에서 성공한 변경 도구(위험 도구·worker)가 없으면, 그 답은 저장하지 않고 "[자동 확인] … 실제로 도구를 호출하거나 바로잡아 다시 답하라"를 USER 메시지로 덧붙여(저장하지 않음) 한 번 더 호출합니다. 요청당 1회, 마지막 단계에서는 하지 않습니다.
- **멈춘 답 다시 묻기**: 도구 호출 없이 끝내려는 답이 (1) 해석하지 못한 도구 호출 문법을 지운 답, (2) 빈 답, (3) 마지막 두 문장이 "~하겠습니다"·"~볼게요"처럼 바로 다음 행동을 예고한 답(`NextActionDetector`, 사용자에게 묻는 답·조건부 제안·앞으로의 약속·동의("그렇게 하겠습니다", "기억하겠습니다") 제외)이면, 그 답은 저장하지 않고 "[자동 진행] … 말한 작업을 지금 도구로 실행하라"를 USER 메시지로 덧붙여(저장하지 않음) 다시 호출합니다. 빈 답은 이력에 `(빈 응답)`을 대신 넣어 역할이 번갈아 오게 합니다. 요청당 3회, 도구가 없거나 마지막 단계면 하지 않습니다.
- **코드만 적은 답 되묻기** (대화형 `pa`만, `LoopSpec.checkCodeAnswer`): 도구 호출 없는 답에 10줄 이상의 코드 블록이 있고(`CodeAnswerDetector`, 사용자에게 묻는 답 제외) 이번 요청에서 성공한 `file_write`·`file_edit`가 없으면, 그 답은 저장하지 않고 "[자동 확인] … 지금 file_write·file_edit로 쓰고, 예시만 요청받았다면 같은 답을 다시 쓰라"를 덧붙여(저장하지 않음) 한 번 더 호출합니다. 요청당 1회, 마지막 단계에서는 하지 않습니다.
- **요청자의 지적**: MCP 작업에서 `retry`로 거절한 사유(`LoopCallbacks.taskNotes`)는 모델을 부를 때마다 이번 요청 메시지 끝에 목록으로 붙인 사본을 보냅니다(저장하지 않음, 작업이 끝나면 사라짐).
- **생각 끄기**: `LoopSpec.thinking`이 false면(MCP `run_task`의 `thinking: false`) 그 루프의 모든 호출을 `ModelRouter.callWithoutThinking`(`chat_template_kwargs.enable_thinking=false`)으로 보냅니다.
- 모델 답변에 텍스트로 새어 나온 도구 호출 문법(`<|tool_call>…`, `<tool_call>…`)은 어댑터에서 제거하고, 지웠는지를 `ModelReply.droppedToolMarkup`으로 알립니다.
- `normalizeIds`: id가 비어 있으면 `call_` + UUID 앞 8자리로 채우고, 한 응답 안에서 id가 중복되지 않도록 합니다.
- `truncate`: 결과가 `agent.tools.max-output-chars`를 넘으면 앞부분만 남기고 끝에 `\n...[truncated N chars]`를 붙입니다.
- 한 응답에 여러 도구 호출이 있으면 순서대로 모두 실행한 뒤 다음 모델 호출로 넘어갑니다.

### 10.3 OrchestratorService.handle

요청 1건(사용자 메시지 1건)의 처리 진입점입니다.

```java
public String handle(SessionContext ctx, String userText) {
    long start = System.currentTimeMillis();
    try {
        List<AgentMessage> history = messageService.loadHistory(ctx.chatId());
        AgentMessage user = AgentMessage.user(userText);
        messageService.append(ctx.chatId(), user, ctx.userId());
        history.add(user);

        LoopSpec spec = new LoopSpec(ctx.model(), mainPrompt,
                                     toolDispatcher.mainToolDefinitions(), props.loop().maxSteps());
        LoopResult result = agentLoop.run(spec, history, mainCallbacks(ctx));

        if (result.status() == LIMIT_EXCEEDED) {
            throw new AgentException(ErrorCode.LOOP_LIMIT);
        }
        return result.text();
    } finally {
        orchestratorRepository.addUsedTime(System.currentTimeMillis() - start);
    }
}
```

- `SessionContext`: `sessionId`, `chatId`, `userId`, `agentId`, `model`
- `mainCallbacks`
  - `onMessage`: ASSISTANT는 `agentId`, TOOL은 도구·워커 이름을 sender_id로 `messageService.append`
  - `dispatch`: `toolDispatcher.dispatch(DispatchContext.main(ctx, toolRegistry.names()), call)`
  - `onStatus`: `wsSender.status(sessionId, status, detail)`
- 메인 도구 목록 = 등록된 모든 tool 정의 + 모든 worker 정의

### 10.4 ToolDispatcher

```java
public String dispatch(DispatchContext dc, ToolCallRequest call)
```

```java
public record DispatchContext(
        SessionContext session,
        boolean allowWorkers,        // 메인 true, 워커 false
        Set<String> allowedTools,    // 메인: 등록된 전체 tool, 워커: 해당 worker의 tools
        String statusPrefix          // 메인: "", 워커: "worker_xxx: "
) {
    public static DispatchContext main(SessionContext s, Set<String> allTools) { ... }
    public static DispatchContext worker(SessionContext s, WorkerDefinition w) { ... }
}
```

아래에서 `onStatus(status, detail)`은 `wsSender.status(session.sessionId(), status, statusPrefix + detail)`을 의미합니다.

처리 순서:

1. `call.name()`이 worker이면
   - `allowWorkers=false`면 `ToolErrors.of("UNKNOWN_TOOL", ...)` 반환 (Worker의 Worker 호출 금지)
   - arguments를 파싱해 `task`(문자열, 필수)를 꺼내고, 실패하면 `INVALID_ARGUMENTS`
   - `onStatus(WORKER_RUNNING, workerName)` 후 `workerService.delegate(dc.session(), worker, task)` 결과 반환
2. tool이 아니거나 `allowedTools`에 없으면 `UNKNOWN_TOOL`
3. arguments를 `JsonNode`로 파싱, 실패하면 `INVALID_ARGUMENTS`
4. `tool.dangerous()`이면 `onStatus(WAITING_APPROVAL, toolName)` 후 `approvalService.requestAndWait(session.sessionId(), call)`이 false면 `ToolErrors.of("REJECTED", "사용자가 승인하지 않았습니다")`
5. `onStatus(TOOL_RUNNING, toolName)` 후 `toolExecutor.executeSafely(tool, args, toolContext)` 결과 반환

`dispatch`는 인터럽트를 제외한 어떤 경우에도 예외를 던지지 않고 결과 문자열을 반환합니다.

---

## 11. Tool

> **이후 변경 (2026-11-18)**: 세션별 도구와 실행 위치는 3.3.
> - 더한 서버 도구: `memory`(위험, memory-skills-design.md 4장), `chat_search`·`chat_read`(6장), `skill_view`(5장, 스킬이 있는 세션만). PC 도구(`file_search`, `shell_exec`의 `yield_sec`, `process`)는 cli-local-agent-design.md 6.6과 background-schedule-design.md 2장.
> - 파일 도구: `file_read`는 결과 한도 안에서 줄 단위로 끊어 다음 위치를 알리고 `FILE_TOO_LARGE`가 없어짐, `file_write`는 이 세션에서 전체를 읽지 않은 기존 파일을 덮어쓰지 않음(`NOT_READ`), `file_edit`는 공백·들여쓰기 차이만 다른 곳이 하나면 맞추고 결과에 `line`(공백 무시면 `diff`), `.json`은 구문 검사(tool-results-design.md 4·5장). 11.5보다 이쪽이 우선합니다.
> - `ssh_exec`: 금지 명령은 승인 전에 `BLOCKED`, 위험 경고는 승인 요청의 `warnings`(approval-safety-design.md 3장). 출력이 잘리면 서버 작업 공간의 `.pa/out/`에 저장하고 `output_file`·`output_lines`(그 세션의 `file_read`가 서버에서 실행될 때만, tool-results-design.md 3장).
> - 위험 도구는 승인 전에 `preview`(diff, `warnings`, 실행해도 실패할 작업 미리 거르기)를 만듭니다(`ToolPreview`, mcp-host-design.md 3.5).
> - 더한 도구 오류 코드: `BLOCKED`, `NOT_READ`, `MEMORY_FULL`, `MEMORY_MATCH_ERROR`, `UNKNOWN_SKILL`, `NOT_FOUND`·`BUSY`(`process`), `CLIENT_TIMEOUT`·`CLIENT_DISCONNECTED`(PC 도구).

### 11.1 인터페이스

```java
public interface AgentTool {
    String name();
    String description();
    String inputSchema();            // JSON Schema 문자열
    boolean dangerous();             // true면 실행 전 사용자 승인
    Duration timeout();
    String execute(JsonNode args, ToolContext ctx) throws Exception;
}

public record ToolContext(String sessionId, Path workspaceRoot) {}
```

- 모든 도구는 Spring 빈으로 등록하고, `ToolRegistry`가 `List<AgentTool>`을 주입받아 이름으로 관리합니다.
- 도구가 의도된 오류(경로 위반, 파일 없음 등)로 실패할 때는 `ToolFailureException(code, message)`를 던집니다.

### 11.2 ToolErrors

```java
public final class ToolErrors {
    private static final ObjectMapper MAPPER = JsonMapper.builder().build();   // tools.jackson.databind

    public static String of(String code, String message) {
        return MAPPER.createObjectNode()
                .put("error", code)
                .put("message", message)
                .toString();
    }
}
```

도구 오류 코드:

| 코드 | 의미 |
|---|---|
| UNKNOWN_TOOL | 존재하지 않거나 허용되지 않은 도구 |
| INVALID_ARGUMENTS | 인자 JSON 파싱 실패 또는 필수 인자 누락 |
| REJECTED | 사용자 거절 또는 승인 대기 시간 초과. 메시지에 "실행하지 않았습니다(변경 없음)"과 재시도 금지를 명시 |
| SKIPPED | 같은 응답에서 앞선 작업이 거절되어 실행하지 않음 |
| TIMEOUT | 도구 실행 시간 초과 |
| FAILED | 예상하지 못한 실행 실패 |
| INTERRUPTED | 실행 중단 |
| WORKER_FAILED | Worker 실패 (타임아웃, 반복 초과, 모델 오류 포함) |
| PATH_NOT_ALLOWED | 작업 공간 밖 경로 접근 |
| FILE_NOT_FOUND | 파일 없음 |
| FILE_TOO_LARGE | 읽기 최대 크기 초과 |
| EDIT_MATCH_ERROR | file_edit의 old_str이 0개 또는 2개 이상 일치 |
| HOST_NOT_ALLOWED | 설정에 없는 SSH 호스트 |

### 11.3 ToolExecutor.executeSafely

```java
public String executeSafely(AgentTool tool, JsonNode args, ToolContext ctx) {
    Future<String> future = toolExecutor.submit(() -> tool.execute(args, ctx));
    try {
        return future.get(tool.timeout().toMillis(), TimeUnit.MILLISECONDS);
    } catch (TimeoutException e) {
        future.cancel(true);
        return ToolErrors.of("TIMEOUT", tool.name() + " 실행 시간이 초과되었습니다");
    } catch (ExecutionException e) {
        if (e.getCause() instanceof ToolFailureException tf) {
            return ToolErrors.of(tf.code(), tf.getMessage());
        }
        log.warn("tool failed: {}", tool.name(), e.getCause());
        return ToolErrors.of("FAILED", String.valueOf(e.getCause().getMessage()));
    } catch (InterruptedException e) {
        future.cancel(true);
        Thread.currentThread().interrupt();
        return ToolErrors.of("INTERRUPTED", "실행이 중단되었습니다");
    }
}
```

- `toolExecutor`는 가상 스레드 `ExecutorService`(`Executors.newVirtualThreadPerTaskExecutor()`)입니다.
- `CompletableFuture`가 아닌 `ExecutorService.submit`의 `Future`를 사용합니다. (`cancel(true)`가 실행 스레드를 인터럽트해야 함)

### 11.4 WorkspacePathResolver

```java
public Path resolve(String relativePath)
```

- 절대 경로, 빈 문자열이 아닌 `null`은 거부합니다. 빈 문자열과 `.`은 작업 공간 루트입니다.
- `root.resolve(path).normalize()`가 `root`로 시작하지 않으면 `PATH_NOT_ALLOWED`
- 대상(또는 존재하는 가장 가까운 상위 경로)이 존재하면 `toRealPath()`가 `root.toRealPath()`로 시작하는지 확인해 심볼릭 링크 탈출을 차단합니다.

### 11.5 파일 도구

| 이름 | 위험 | 인자 (JSON Schema 요약) | 동작 | 결과 |
|---|---|---|---|---|
| file_list | 아니오 | `path`(string, 선택, 기본 ".") | 디렉터리 항목 나열 (1단계) | `[{"name","type":"file"\|"dir","size"}]` JSON |
| file_read | 아니오 | `path`(string, 필수), `offset_line`(int, 선택, 1부터), `limit_lines`(int, 선택) | UTF-8로 읽기. 파일 크기가 `max-read-bytes` 초과면 `FILE_TOO_LARGE` | 파일 내용 (줄 범위 지정 시 해당 범위) |
| file_write | 예 | `path`(필수), `content`(필수) | 상위 디렉터리 생성 후 덮어쓰기 | `{"written_bytes": N}` |
| file_edit | 예 | `path`(필수), `old_str`(필수), `new_str`(필수) | `old_str`이 정확히 1회 일치할 때만 치환 | `{"replaced": 1}` |

- 모든 경로는 `WorkspacePathResolver`를 거칩니다.
- 타임아웃은 `agent.tools.file.timeout`입니다.

### 11.6 SSH 도구 (ssh_exec)

| 항목 | 내용 |
|---|---|
| 위험 | 예 |
| 인자 | `host`(string, 필수, `agent.tools.ssh.hosts`의 별칭), `command`(string, 필수) |
| 결과 | `{"exit_code": N, "stdout": "...", "stderr": "..."}` |
| 타임아웃 | `agent.tools.ssh.timeout` |

- 설정에 없는 host 별칭이면 `HOST_NOT_ALLOWED`
- `known_hosts` 파일을 사용하고 `StrictHostKeyChecking=yes`로 설정합니다.
- 개인키는 `private-key` 경로에서 읽습니다. (읽기 전용 마운트)
- 명령 실행 중 인터럽트(타임아웃 포함)되면 채널과 세션을 즉시 `disconnect()`합니다. `finally`에서도 항상 정리합니다.
- stdout, stderr는 각각 `max-output-chars`를 넘으면 잘라냅니다.

---

## 12. Worker

> **이후 변경 (2026-11-18)**: worker 입력에 `context`(부모가 이미 읽은 내용·제약, 자식의 첫 메시지 뒤에 붙임)와 `tasks`(1~5개, 차례로 실행해 `[1/3] …`으로 합침)를 더했고, `task`나 `tasks` 중 하나가 필요합니다. worker 프롬프트는 "바꾼 것 / 확인한 사실 / 하지 못한 것과 이유"로 보고합니다(loop-control-design.md 4장). worker 안의 도구는 세션의 실행 위치를 따르고(`pa`면 PC), `run_task`의 `tools`로 걸러집니다. worker 제한 시간에는 승인 대기 시간을 넣지 않습니다(approval-safety-design.md 5장).

### 12.1 정의

```java
public record WorkerDefinition(String name, String description, String systemPrompt,
                               List<String> tools, int maxSteps, Duration timeout) {}
```

- `WorkerRegistry`가 `agent.workers` 설정에서 생성하며, 시스템 프롬프트는 시작 시 리소스에서 읽어 둡니다.
- 모델에 노출되는 Worker 도구 정의:

```json
{
  "name": "worker_file",
  "description": "<agent.workers.worker_file.description>",
  "parameters": {
    "type": "object",
    "properties": {
      "task": { "type": "string", "description": "위임할 작업의 목표와 필요한 정보 전체" }
    },
    "required": ["task"]
  }
}
```

### 12.2 WorkerService.delegate

```java
public String delegate(SessionContext ctx, WorkerDefinition worker, String task) {
    String callId = UUID.randomUUID().toString();
    workerCallRepository.start(callId, worker.name(), ctx.sessionId(), task);
    orchestratorRepository.addCallId(callId);
    long start = System.currentTimeMillis();

    Future<LoopResult> future = workerExecutor.submit(() -> agentLoop.run(
            new LoopSpec(ctx.model(), worker.systemPrompt(),
                         toolRegistry.definitionsOf(worker.tools()), worker.maxSteps()),
            new ArrayList<>(List.of(AgentMessage.user(task))),
            workerCallbacks(ctx, worker)));
    try {
        LoopResult result = future.get(worker.timeout().toMillis(), TimeUnit.MILLISECONDS);
        long used = System.currentTimeMillis() - start;
        if (result.status() == LoopResult.Status.COMPLETED) {
            workerCallRepository.finish(callId, used);
            return result.text();
        }
        workerCallRepository.markFailed(callId, "LOOP_LIMIT", used);
        return ToolErrors.of("WORKER_FAILED", worker.name() + " 최대 반복 횟수 초과");
    } catch (TimeoutException e) {
        future.cancel(true);
        workerCallRepository.markFailed(callId, "TIMEOUT", System.currentTimeMillis() - start);
        return ToolErrors.of("WORKER_FAILED", worker.name() + " 실행 시간 초과");
    } catch (ExecutionException e) {
        workerCallRepository.markFailed(callId, String.valueOf(e.getCause().getMessage()),
                                        System.currentTimeMillis() - start);
        return ToolErrors.of("WORKER_FAILED", String.valueOf(e.getCause().getMessage()));
    } catch (InterruptedException e) {
        future.cancel(true);
        workerCallRepository.markFailed(callId, "INTERRUPTED", System.currentTimeMillis() - start);
        Thread.currentThread().interrupt();
        return ToolErrors.of("INTERRUPTED", "실행이 중단되었습니다");
    } finally {
        orchestratorRepository.removeCallId(callId);
    }
}
```

- `workerCallbacks`
  - `onMessage`: 아무것도 저장하지 않습니다. (Worker 내부 대화는 메인 대화에 저장하지 않음)
  - `dispatch`: `toolDispatcher.dispatch(DispatchContext.worker(ctx, worker), call)` (위험 도구 승인은 같은 세션으로 요청)
  - `onStatus`: `wsSender.status(sessionId, status, worker.name() + ": " + detail)`
- Worker의 최종 텍스트(또는 오류 JSON)는 메인 루프에서 TOOL 메시지로 저장됩니다.

---

## 13. WebSocket 프로토콜

### 13.1 연결과 인증

- 엔드포인트: `/ws/agent?token={AGENT_ACCESS_TOKEN}`
- `TokenHandshakeInterceptor`가 쿼리 파라미터 `token`을 `agent.auth.token`과 상수 시간 비교(`MessageDigest.isEqual`)하고, 불일치 시 핸드셰이크를 거부(HTTP 401)합니다.
- 인증된 사용자 ID는 `agent.auth.user-id`입니다.
- 연결 직후 `WebSocketSession`을 `ConcurrentWebSocketSessionDecorator(session, 10_000, 512 * 1024)`로 감싸서 보관합니다. (여러 스레드에서 동시에 전송하기 때문)
- WebSocket 연결 1개당 채팅 세션 1개를 사용합니다.

### 13.2 메시지 형식

모든 메시지는 JSON이며 `type` 필드로 구분합니다.

**클라이언트 → 서버**

| type | 필드 | 설명 |
|---|---|---|
| `session.start` | `chat_id`(number, 선택), `model`(string, 선택) | 세션 시작. `chat_id`가 없으면 새 대화 생성, 있으면 기존 대화 이어가기. `model`이 없으면 `agent.default-model` |
| `chat.send` | `text`(string, 필수) | 사용자 메시지 전송 |
| `approval.response` | `approval_id`(string), `approved`(boolean) | 위험 도구 승인 응답 |

**서버 → 클라이언트**

| type | 필드 | 설명 |
|---|---|---|
| `session.started` | `session_id`, `chat_id`, `model` | 세션 시작 완료 |
| `agent.status` | `state`(THINKING / TOOL_RUNNING / WORKER_RUNNING / WAITING_APPROVAL), `detail` | 진행 상태 |
| `tool.approval_request` | `approval_id`, `tool_name`, `arguments`(원본 문자열), `timeout_sec` | 승인 요청 |
| `chat.reply` | `chat_id`, `text`, `tool_count`, `changes`(`[{name, target}]`), `tool_errors`(`[{name, error}]`) | 최종 응답과 모델 답변과 무관한 실제 결과: 이번 요청의 도구 실행 횟수, 실제로 실행된 변경 작업(위험 도구·worker), 실행되지 않았거나 실패한 도구. 클라이언트는 도구를 쓴 요청이면 "실제로 실행된 변경: …/없음"을, 실패가 있으면 경고를 답변 아래에 표시 |
| `error` | `code`, `message` | 오류 |

예시:

```json
{"type": "session.start", "chat_id": null}
{"type": "session.started", "session_id": "3f2a...", "chat_id": 42, "model": "local"}
{"type": "chat.send", "text": "홈 서버 디스크 용량 확인해줘"}
{"type": "agent.status", "state": "THINKING", "detail": null}
{"type": "tool.approval_request", "approval_id": "a91c...", "tool_name": "ssh_exec", "arguments": "{\"host\":\"home-server\",\"command\":\"df -h\"}", "timeout_sec": 60}
{"type": "approval.response", "approval_id": "a91c...", "approved": true}
{"type": "agent.status", "state": "TOOL_RUNNING", "detail": "ssh_exec"}
{"type": "chat.reply", "chat_id": 42, "text": "현재 루트 파티션은 72% 사용 중입니다."}
```

**이후 추가된 메시지 (요약, 2026-11-18)**: CLI가 도입한 protocol 2 위에 필드·`type`을 더하는 방식이고, 클라이언트는 모르는 필드·`type`을 무시하므로 이전 클라이언트도 동작합니다. 선택 기능은 서버가 `session.started`·`host.registered`의 `features`로 알린 것만 클라이언트가 씁니다(`chat.steer`, `tool.approval_state`, `process.exited`). 형식은 각 설계서를 따릅니다.

| 방향 | type / 필드 | 용도 | 설계 |
|---|---|---|---|
| → 서버 | `session.start`의 `client`(`type`: web·cli, `protocol`, `features`, 작업 폴더·OS·셸) | 클라이언트 종류별 도구·프롬프트 | cli-local-agent-design.md 3.1 |
| → 서버 | `session.start`의 `client.skills`, `host.register`의 `skills` | PC의 `.agents/skills/*/SKILL.md` 원문. 서버가 해석해 세션 스냅샷에 넣음 | memory-skills-design.md 5.2 |
| → 서버 | `chat.list`(`query`로 메시지 검색), `chat.history` | 대화 목록·이어가기 | chat-history-mcp-design.md 3.4, memory-skills-design.md 6장 |
| → 서버 | `chat.cancel` | 진행 중인 요청 취소 | cli-local-agent-design.md 3.3 |
| → 서버 | `chat.steer` | 진행 중인 요청에 메시지 끼워 넣기 (`features`에 `chat.steer`). 실행 중이 아니면 `STEER_NOT_APPLIED` | loop-control-design.md 6장 |
| → 서버 | `process.exited` | `pa`의 백그라운드 명령이 끝남. 그 대화에 알림 저장 (`features`에 `process.exited`) | background-schedule-design.md 2.3 |
| → 서버 | `tool.result`, `tool.check_result` | 내 PC에서 실행한 도구 결과, 승인 전 미리 확인 결과(금지면 `error: BLOCKED`, `warnings`, PC의 항상 허용 목록이면 `always_allowed`) | cli-local-agent-design.md 3.3, mcp-host-design.md 3.5, approval-safety-design.md 6장 |
| → 서버 | `tool.approval_state` | `pa`가 로컬 승인을 묻는 동안(`asking`) 요청·작업 시계를 멈춤 (`features`에 `tool.approval_state`) | approval-safety-design.md 5·6장 |
| → 서버 | `host.register` | 작업 호스트(`pa host`) 등록 | mcp-host-design.md 3.1 |
| ← 서버 | `session.started`의 `client_tools`, `limits`, `features` | 서버가 채택한 클라이언트 도구·한도, 지원하는 기능 | cli-local-agent-design.md 3.2 |
| ← 서버 | `tool.execute`, `tool.cancel`, `tool.check` | 도구를 내 PC에서 실행·중단·미리 확인 | cli-local-agent-design.md 3.3, mcp-host-design.md 3.5 |
| ← 서버 | `tool.approval_request`의 `warnings` | 위험 경고·구문 오류 등 승인 화면에 보일 문장 | approval-safety-design.md 3.4, tool-results-design.md 4장 |
| ← 서버 | `tool.activity` | 서버에서 실행하는 도구 표시 | cli-local-agent-design.md 3.3 |
| ← 서버 | `chat.delta` | 답변 실시간 표시 (`features`에 `chat.delta`) | model-streaming-design.md 4.9 |
| ← 서버 | `chat.list.result`, `chat.history.result` | 대화 목록·이력 | chat-history-mcp-design.md 3.4 |
| ← 서버 | `host.registered`(`features`), `host.task` | 작업 호스트 등록 결과, 맡은 MCP 작업 알림 | mcp-host-design.md 3.2, approval-safety-design.md 6장 |
| ← 서버 | `chat.notice` | 요청 없이 생긴 알림(백그라운드 명령 끝, 예약 작업 결과) | background-schedule-design.md 2.3·3.5 |

### 13.3 클라이언트 오류 코드 (ErrorCode)

| 코드 | 상황 |
|---|---|
| INVALID_MESSAGE | JSON 파싱 실패, 알 수 없는 type, 필수 필드 누락 |
| SESSION_NOT_STARTED | `session.start` 전에 다른 메시지 수신 |
| SESSION_ALREADY_STARTED | 같은 연결에서 `session.start` 재요청 |
| CHAT_NOT_FOUND | 존재하지 않거나 다른 사용자의 chat_id |
| MODEL_NOT_FOUND | 등록되지 않은 모델 이름 |
| BUSY | 같은 세션에서 이전 요청 처리 중 |
| MODEL_UNAVAILABLE | 재시도 후에도 모델 서버 응답 실패 |
| MODEL_TIMEOUT | 모델 응답 시간 초과 (비스트리밍: 응답 전체, 스트리밍: 조각 사이). 재시도하지 않음 (model-streaming-design.md) |
| MODEL_OUTPUT_LIMIT | 응답이 출력 한도를 다시 넘음 (model-streaming-design.md 4.6) |
| LOOP_LIMIT | 최대 반복 횟수 초과 |
| COMMAND_FAILED | MCP `run_task`의 `commands` 중 명령이 실패해 멈춤 (09_엠마_피드백_2_개선안.md, IMPLEMENTATION_NOTES "엠마 피드백 2차 반영") |
| REQUEST_TIMEOUT | 요청 처리 시간 초과 |
| CANCELLED | 요청 취소 (cli-local-agent-design.md 3.4) |
| CONTEXT_EXCEEDED | 이력을 줄여도 모델 컨텍스트를 넘음 |
| INVALID_ARGUMENT, TASK_NOT_FOUND, APPROVAL_NOT_FOUND, INTERRUPTED | MCP 작업 (chat-history-mcp-design.md) |
| CLIENT_NOT_CONNECTED, CLIENT_NAME_TAKEN, CLIENT_REPLACED | 작업 호스트 (mcp-host-design.md 3.4) |
| STEER_NOT_APPLIED | `chat.steer`를 반영하지 못함(진행 중인 요청이 없거나 끝나는 순간에 옴). 클라이언트는 요청의 끝으로 보지 않음 (loop-control-design.md 6장) |
| INTERNAL_ERROR | 그 외 예상하지 못한 오류 |

- 오류 메시지: `INTERNAL_ERROR`가 아닌 `AgentException`과 `MODEL_TIMEOUT`·`MODEL_OUTPUT_LIMIT`은 예외 메시지를, 그 밖은 기본 문구를 보냅니다(`ErrorCode.messageOf`). 내부 정보가 섞일 수 있는 연결 실패·내부 오류는 기본 문구만 나갑니다.

### 13.4 처리 흐름

**session.start**

1. 이미 세션이 있으면 `SESSION_ALREADY_STARTED`
2. 모델 이름 검증 (`MODEL_NOT_FOUND`)
3. `chat_id`가 없으면 `chat` 행 생성, 있으면 `findByPidAndUserId`로 조회 (`CHAT_NOT_FOUND`)
4. `session_id`(UUID) 생성 후 Redis `chat_session` 생성
5. `WsSessionRegistry`에 매핑 후 `session.started` 전송

**chat.send**

1. 세션 확인 (`SESSION_NOT_STARTED`), `RunningSessions.tryStart(sessionId)` 실패 시 `BUSY`
2. `chatSessionRepository.touch(sessionId)`
3. `agentExecutor`에서 비동기로 실행하고, 요청 타임아웃을 적용합니다.

```java
agentExecutor.submit(() -> {
    Future<String> run = agentExecutor.submit(() -> orchestratorService.handle(ctx, text));
    try {
        String reply = run.get(props.loop().requestTimeout().toMillis(), TimeUnit.MILLISECONDS);
        wsSender.reply(sessionId, ctx.chatId(), reply);
    } catch (TimeoutException e) {
        run.cancel(true);
        wsSender.error(sessionId, ErrorCode.REQUEST_TIMEOUT);
    } catch (ExecutionException e) {
        wsSender.error(sessionId, toErrorCode(e.getCause()));   // AgentException → code, ModelUnavailable → MODEL_UNAVAILABLE, 그 외 INTERNAL_ERROR
    } catch (InterruptedException e) {
        run.cancel(true);
        Thread.currentThread().interrupt();
    } finally {
        runningSessions.finish(sessionId);
        chatSessionRepository.touch(sessionId);
    }
});
```

**approval.response**

- `approvalService.complete(sessionId, approvalId, approved)`. 다른 세션의 approval_id이거나 이미 처리된 경우 무시합니다.

**연결 종료 (afterConnectionClosed)**

- `approvalService.rejectAll(sessionId)`로 대기 중인 승인을 모두 거절 처리합니다.
- `WsSessionRegistry`에서 매핑을 제거합니다.
- 실행 중인 요청은 계속 진행되어 결과가 DB에 저장되며, 전송은 연결이 없으면 생략합니다.
- Redis `chat_session`은 TTL로 만료되도록 둡니다.

### 13.5 WsSender

- `status`, `approvalRequest`, `reply`, `error` 메서드를 제공합니다.
- 대상 세션이 없거나 닫혀 있으면 전송하지 않고 debug 로그만 남깁니다.
- 전송 중 `IOException`은 warn 로그만 남기고 호출자에게 전파하지 않습니다.
- 실제 전송은 인터럽트되지 않는 별도 스레드에서 하고 호출자는 끝날 때까지 기다립니다. 요청 취소는 에이전트 스레드를 인터럽트하는데, Tomcat은 인터럽트된 스레드가 보내면 WebSocket 연결을 닫기 때문입니다. 호출자의 인터럽트 상태는 그대로 남깁니다(IMPLEMENTATION_NOTES "요청 취소가 WebSocket 연결을 끊던 문제").

---

## 14. 승인 (ApprovalService)

> **이후 변경**: 승인 받을 곳은 `ToolApprover`로 나뉩니다. 웹·CLI 세션은 `ApprovalService`(이 장), MCP 작업은 `McpApprovalGateway`(요청자의 `respond_approval`, 미리 승인 `approve_*`, 예약 작업은 미리 승인한 것만, chat-history-mcp-design.md 4장·background-schedule-design.md 3.4), 작업 호스트는 `pa host`의 승인 방식(mcp-host-design.md 4장)을 따릅니다. 승인 요청에는 `preview`의 diff와 `warnings`가 붙고(`tool.approval_request.warnings`), 금지 명령은 승인 요청 없이 `BLOCKED`입니다. 승인을 기다리는 동안에는 `RequestClocks.paused`로 그 세션의 제한 시간 시계가 멈춥니다(approval-safety-design.md 5장). 결과는 `ApprovalDecision`(승인, 거절 이유, MCP `retry`)입니다.

```java
public class ApprovalService {
    // approvalId → (sessionId, CompletableFuture<Boolean>)
    public boolean requestAndWait(String sessionId, ToolCallRequest call);
    public void complete(String sessionId, String approvalId, boolean approved);
    public void rejectAll(String sessionId);
}
```

`requestAndWait`:

1. 세션이 연결되어 있지 않으면 즉시 `false`
2. `approval_id`(UUID)와 `CompletableFuture<Boolean>`을 맵에 등록
3. `tool.approval_request` 전송 (`timeout_sec` = `agent.approval.timeout`)
4. `future.get(timeout)`으로 대기. 타임아웃이면 `false`
5. 인터럽트되면 인터럽트 상태를 복구하고 `false`
6. `finally`에서 맵에서 제거

---

## 15. 장애 복구

### 15.1 서버 시작 시 (RecoveryRunner)

`ApplicationReadyEvent`에서 실행합니다.

```java
@EventListener(ApplicationReadyEvent.class)
public void recover() {
    orchestratorRepository.ensureExists();
    for (String callId : orchestratorRepository.getRunningCallIds()) {
        workerCallRepository.markFailed(callId, "서버 재시작으로 중단", 0);
        orchestratorRepository.removeCallId(callId);
    }
}
```

- `workers_id`에는 진행 중인 call_id만 있으므로 이 목록이 복구 대상입니다.
- 해당 call_id의 worker_call 키가 이미 없으면 `markFailed`는 아무것도 하지 않습니다. (키를 새로 만들지 않음)

### 15.2 대화 이력 보정

- 7.5 `loadHistory`의 2단계에서 처리합니다.
- Redis에서는 상태 값으로 세션을 검색할 수 없으므로, 서버 시작 시 전체를 훑지 않고 해당 대화가 다시 사용될 때 보정합니다.
- 중단된 도구는 자동 재실행하지 않습니다. (SSH, 파일 쓰기 등 부작용이 있는 작업의 중복 실행 방지)

### 15.3 MCP 작업과 예약 (이후 추가)

- 서버가 시작되면(`ApplicationReadyEvent`) `McpTaskService`가 `agent:mcp_queue`의 대기 작업을 넣은 순서대로, 작업이 아직 `queued`이고 원래 요청(`agent:mcp_task_spec`)이 있으면 다시 실행기에 넣습니다. 작업 호스트 작업은 `pa host`가 다시 연결될 때까지 60초 기다립니다. 실행 중이던 작업은 이어 하지 않고 조회할 때 `INTERRUPTED`입니다(loop-control-design.md 3.1).
- `ScheduleService`는 시작하면 30초마다 예약을 확인합니다. 서버가 꺼져 있어 10분 넘게 늦은 실행은 하지 않고 `last_status`를 `missed`로 둡니다(background-schedule-design.md 3.4).

---

## 16. 실패 및 타임아웃 정책

도구와 Worker의 실패는 예외로 끝내지 않고 **TOOL 메시지로 모델에 전달**합니다. 모델이 재시도하거나 사용자에게 원인을 설명할 수 있도록 하기 위함입니다.

| 대상 | 설정 키 | 기본값 | 실패 시 처리 |
|---|---|---|---|
| 파일 도구 | `agent.tools.file.timeout` | 10s | TOOL 메시지 `TIMEOUT` |
| SSH 도구 | `agent.tools.ssh.timeout` | 60s | TOOL 메시지 `TIMEOUT`, 채널·세션 종료 |
| Worker | `agent.workers.*.timeout`, `max-steps` | 3m / 5m, 15 / 10 (제한 시간에 승인 대기 시간은 넣지 않음, approval-safety-design.md 5장) | TOOL 메시지 `WORKER_FAILED`, worker_call FAILED |
| 모델 호출 | `agent.model-call.*` | 재시도 2회, 1s 간격 증가, 읽기 300s(비스트리밍) / 조각 간격 180s(스트리밍) | 연결 실패·5xx는 `MODEL_UNAVAILABLE`, 시간 초과는 재시도 없이 `MODEL_TIMEOUT` (Worker 안에서는 `WORKER_FAILED`) |
| 모델 출력 길이 | `agent.models[].max-output-tokens` | 8192 | 한 번 나눠서 하라고 되묻고, 또 넘으면 `MODEL_OUTPUT_LIMIT` |
| 승인 대기 | `agent.approval.timeout` | 60s | TOOL 메시지 `REJECTED` |
| 메인 루프 반복 | `agent.loop.max-steps` | 10 | 클라이언트 `LOOP_LIMIT` |
| 요청 전체 | `agent.loop.request-timeout` | 30m (승인 대기 시간은 넣지 않음) | 루프 인터럽트, 클라이언트 `REQUEST_TIMEOUT` |
| CLI·작업 호스트 도구 | `agent.client-tools.*` | 파일 15s, 검색 30s, 셸 120s(최대 20m), 결과 여유 10s, 로컬 승인 5m | TOOL 메시지 `CLIENT_TIMEOUT`, 연결이 없으면 `CLIENT_DISCONNECTED` (cli-local-agent-design.md 5.3) |
| MCP 작업 | `agent.mcp.task-timeout`, `approval-timeout`, `max-steps` | 30m(승인 대기 시간은 넣지 않음), 10m, 20 (`run_task`의 `max_steps`로 최대 50) | 작업 `REQUEST_TIMEOUT`, 승인 대기 초과는 거절, 반복 초과는 `LOOP_LIMIT` (chat-history-mcp-design.md 4.4) |

- 요청 타임아웃으로 루프가 중단되면 응답 없는 도구 호출이 남을 수 있으며, 다음 요청 시 15.2에 따라 보정됩니다.

---

## 17. Docker

### 17.1 app Dockerfile (`app/Dockerfile`)

```dockerfile
FROM eclipse-temurin:21-jdk AS build
WORKDIR /src
COPY . .
RUN ./gradlew bootJar --no-daemon

FROM eclipse-temurin:21-jre
WORKDIR /app
COPY --from=build /src/build/libs/app.jar app.jar
EXPOSE 9000
ENTRYPOINT ["java", "-jar", "/app/app.jar"]
```

`build.gradle`에서 plain jar 생성을 끄고 bootJar 파일명을 고정합니다.

```groovy
tasks.named('jar') { enabled = false }
tasks.named('bootJar') { archiveFileName = 'app.jar' }
```

### 17.2 docker-compose.yml

```yaml
services:
  web:
    image: nginx:1.27
    restart: unless-stopped
    ports:
      # LAN에는 열지 않는다: 서버 Tailscale IP(.env의 WEB_BIND_ADDRESS)와 서버 내부 점검용 127.0.0.1에만 바인딩
      - "127.0.0.1:8088:80"
      - "${WEB_BIND_ADDRESS:?.env에 WEB_BIND_ADDRESS(서버 Tailscale IP, tailscale ip -4 결과)를 설정하세요}:8088:80"
    volumes:
      - ./web:/usr/share/nginx/html:ro
      - ./docker/nginx.conf:/etc/nginx/conf.d/default.conf:ro
      # PC의 pa가 받아 가는 CLI 묶음 (scripts/pack-cli.sh가 만듦, /cli/)
      - ./dist/cli:/usr/share/nginx/cli:ro
    depends_on:
      - app

  app:
    build: ./app
    restart: unless-stopped
    env_file: .env
    environment:
      MYSQL_HOST: mysql
      REDIS_HOST: redis
      LLAMA_BASE_URL: http://llama:8080
      # 배포로 컨테이너를 새로 만들어도 로그가 남도록 서버 디스크(./logs)에도 쓴다 (14일·1GB까지)
      LOG_FILE: /logs/app.log
    volumes:
      - ./workspace:/workspace
      - ./secrets/ssh:/run/secrets/ssh:ro
      - ./logs:/logs
    depends_on:
      mysql:
        condition: service_healthy
      redis:
        condition: service_healthy
      llama:
        condition: service_started

  llama:
    image: ghcr.io/ggml-org/llama.cpp:server-cuda
    restart: unless-stopped
    command: >
      -m /models/${LLAMA_MODEL_FILE}
      --alias ${LLAMA_MODEL}
      -ngl 99 --tensor-split 2,1 -ot "exps=CPU"
      --jinja -c ${LLAMA_CTX_SIZE:-32768} --parallel 1
      --host 0.0.0.0 --port 8080
      ${LLAMA_EXTRA_ARGS:-}
    volumes:
      - ./models:/models:ro
    deploy:
      resources:
        reservations:
          devices:
            - driver: nvidia
              count: all
              capabilities: [gpu]

  redis:
    image: redis:7.4
    restart: unless-stopped
    command: ["redis-server", "--appendonly", "yes"]
    volumes:
      - redis-data:/data
    healthcheck:
      test: ["CMD", "redis-cli", "ping"]
      interval: 5s
      retries: 10

  mysql:
    image: mysql:8.4
    restart: unless-stopped
    environment:
      MYSQL_DATABASE: ${MYSQL_DATABASE}
      MYSQL_USER: ${MYSQL_USER}
      MYSQL_PASSWORD: ${MYSQL_PASSWORD}
      MYSQL_ROOT_PASSWORD: ${MYSQL_ROOT_PASSWORD}
      TZ: Asia/Seoul
    volumes:
      - mysql-data:/var/lib/mysql
    healthcheck:
      test: ["CMD-SHELL", "mysqladmin ping -h localhost -uroot -p$$MYSQL_ROOT_PASSWORD"]
      interval: 5s
      retries: 20

volumes:
  redis-data:
  mysql-data:
```

- 호스트에 NVIDIA Container Toolkit이 설치되어 있어야 합니다.
- web은 LAN에 열지 않고 서버 Tailscale IP(`.env`의 `WEB_BIND_ADDRESS`)와 `127.0.0.1`에만 바인딩합니다.
- 모든 서비스는 `restart: unless-stopped`입니다. 부팅 시에는 systemd 유닛(`scripts/systemd/personal-agent.service`)이 `WEB_BIND_ADDRESS`가 생길 때까지 기다린 뒤 `docker compose up -d`를 실행합니다(배포 가이드 2.8).
- Redis는 AOF(`--appendonly yes`)와 볼륨으로 영속화합니다. (15.1 복구, 15.3 MCP 대기 작업 이어 실행, 8.5 seq 카운터가 Redis 데이터에 의존)
- llama 이미지는 동작 확인 후 특정 빌드 태그로 고정합니다.
- app의 `./logs` 마운트와 `LOG_FILE`은 배포로 컨테이너를 새로 만들어도 앱 로그를 남기기 위한 것입니다(배포 가이드 9.1).

### 17.3 nginx.conf (`docker/nginx.conf`)

```nginx
server {
    listen 80;

    # Docker 내장 DNS. app 컨테이너가 재생성되어 IP가 바뀌어도 요청 시점에 다시 조회한다
    resolver 127.0.0.11 valid=10s ipv6=off;

    location / {
        root /usr/share/nginx/html;
        try_files $uri /index.html;
        # 배포 뒤 브라우저가 이전 app.js·index.html을 쓰지 않도록 매번 확인한다 (바뀌지 않았으면 304)
        add_header Cache-Control "no-cache";
    }

    # pa 자동 업데이트: 배포 때 scripts/pack-cli.sh가 만든 묶음(pa.tgz)과 버전(version.json).
    # 없는 파일은 index.html로 돌리지 않고 404 (pa는 자동 업데이트를 모르는 서버로 보고 넘어감)
    location /cli/ {
        root /usr/share/nginx;
        add_header Cache-Control "no-cache";
    }

    # MCP 서버 (다른 AI 에이전트가 작업을 맡김). run_task·get_task가 최대 55초 기다리므로 읽기 시간을 넉넉히 둔다
    location = /mcp {
        set $app_upstream http://app:9000;
        proxy_pass $app_upstream;
        proxy_http_version 1.1;
        proxy_set_header Host $host;
        proxy_set_header Connection "";
        proxy_buffering off;
        proxy_read_timeout 120s;
    }

    location /ws/ {
        set $app_upstream http://app:9000;
        proxy_pass $app_upstream;
        proxy_http_version 1.1;
        proxy_set_header Upgrade $http_upgrade;
        proxy_set_header Connection "upgrade";
        proxy_set_header Host $host;
        proxy_read_timeout 3600s;
    }
}
```

- `/cli/`: PC의 `pa`가 설치·자동 업데이트에 쓰는 묶음과 버전. 토큰 없이 받습니다(cli-auto-update-design.md 3.3).
- `/app/`: 데스크톱 앱 설치 파일(`Emma-Setup.exe`)과 자동 업데이트(`latest.yml`, 버전별 설치 파일·blockmap). 토큰 없이 받습니다(desktop-app-design.md 3.1).
- `/mcp`: MCP 서버. `run_task`·`get_task`가 최대 55초 기다리므로 읽기 시간 120초(chat-history-mcp-design.md 4.2).
- `resolver 127.0.0.11`과 변수 `proxy_pass`: app 컨테이너가 다시 만들어져 IP가 바뀌어도 요청 때 다시 찾게 합니다.

---

## 18. 프롬프트

프롬프트는 운영하며 자주 다듬으므로 내용은 `app/src/main/resources/prompts/`의 파일이 기준입니다(처음 버전은 git 기록). 세션의 클라이언트 종류에 따라 `OrchestratorService.systemPrompt`가 하나를 고릅니다.

| 파일 | 쓰는 곳 | 채우는 자리 | 설계 |
|---|---|---|---|
| `main-system.md` | 웹 채팅 | 없음 | 이 문서 |
| `main-cli.md` | CLI `pa` | `{workspace_name}`, `{os}`, `{shell}` | cli-local-agent-design.md 5.6 |
| `main-mcp.md` | MCP 작업 (서버 작업 공간) | 없음 | chat-history-mcp-design.md 4.6 |
| `main-mcp-host.md` | MCP 작업 (작업 호스트 `pa host`) | `{host}`, `{workspace_name}`, `{os}`, `{shell}` | mcp-host-design.md 4.7 |
| `worker-file.md` | `worker_file` | 없음 | 이 문서 12장 |
| `worker-server.md` | `worker_server` | 없음 | 이 문서 12장 |

공통 규칙 (메인 프롬프트):

- 이름은 엠마(Emma)로 소개하고, 모델·개발사 이름으로 소개하지 않습니다. 사용자(요청자)가 쓴 언어로 답합니다.
- 도구 없이 답할 수 있으면 도구를 쓰지 않고, 도구를 쓰면 결과를 확인한 뒤 답합니다.
- 도구 결과에 `error`가 있으면 그 작업은 실행되지 않았거나 실패한 것이므로 했다고 보고하지 않습니다.
- 파일 도구가 있는 프롬프트: `REJECTED`(승인 거절)·`BLOCKED`(금지 명령)는 인자나 도구를 바꿔 같은 목적으로 다시 시도하지 않고, 큰 파일은 `file_read`의 `offset_line`·`limit_lines`로 필요한 부분만 읽습니다. 셸 결과에 `output_file`이 있으면 출력이 잘린 것이니 그 파일에서 필요한 줄만 읽습니다(tool-results-design.md 3.3).
- 메인 프롬프트: 앞으로도 지킬 선호·사실은 `memory`로 짧게 저장하고(MCP 프롬프트는 요청자가 기억하라고 할 때만), 예전 대화가 필요하면 `chat_search`로 찾아 `chat_read`로 읽습니다(memory-skills-design.md 4.3·6장). worker에 맡길 때 이미 읽은 내용·제약은 `context`에, 서로 관계없는 여러 작업은 `tasks`(최대 5개)로 한 번에 맡깁니다(loop-control-design.md 4장).
- `main-cli.md`·`main-mcp-host.md`: 1분 넘게 걸릴 명령은 `yield_sec`로 백그라운드로 돌리고 `process`로 확인하며, 같은 명령을 다시 시작하지 않습니다(background-schedule-design.md 2.4).
- worker 프롬프트(`worker-file.md`·`worker-server.md`)는 "바꾼 것 / 확인한 사실 / 하지 못한 것과 이유" 세 항목으로 보고합니다.
- 메인 프롬프트 끝에는 세션을 시작할 때 고정한 기억·스킬 목록을 붙입니다(`PromptSnapshots`, 3.3). worker 프롬프트에는 붙이지 않습니다.

---

## 19. 웹 클라이언트 (`web/`)

정적 파일 3개(`index.html`, `app.js`, `style.css`)로 구성하며, 프레임워크와 빌드 도구를 사용하지 않습니다.

| 기능 | 동작 |
|---|---|
| 연결 | 토큰 입력 후 `/ws/agent?token=...`로 연결. 토큰은 메모리에만 보관 |
| 세션 시작 | 연결 직후 최근 대화 목록(`chat.list`)을 표시. 항목을 누르면 그 대화를 이어가고, **새 대화** 버튼은 새 대화 → `session.start` (`chat-history-mcp-design.md` 3.6으로 갱신, 기존 chat_id 입력란은 제거) |
| 메시지 전송 | 입력창 + 전송 버튼(Enter 전송, Shift+Enter 줄바꿈) → `chat.send`. 응답을 기다리는 중에 보내면 `chat.steer`(서버가 지원할 때, 아니면 전송 버튼 비활성화) |
| 대화 표시 | 사용자 메시지와 `chat.reply`를 말풍선으로 표시 |
| 상태 표시 | `agent.status`를 입력창 위 한 줄로 표시 |
| 승인 | `tool.approval_request` 수신 시 도구 이름, 인자, 위험 경고(`warnings`가 있을 때 목록), 남은 시간을 모달로 표시하고 승인/거절 버튼 → `approval.response`. 시간이 지나면 모달 자동 닫기 |
| 오류 | `error`를 대화 영역에 오류 스타일로 표시하고 전송 버튼 활성화 |
| 연결 끊김 | 상태 표시 후 재연결 버튼 제공 (자동 재연결 없음) |
| 실제 결과 | `chat.reply`의 `changes`·`tool_errors`로 "실제로 실행된 변경: …/없음"과 실패 경고를 답 아래에 표시 |
| 실시간 답변 | `session.start`에 `features: ["chat.delta"]`. `chat.delta`를 받으면 답을 만들어지는 대로 그림 (model-streaming-design.md 4.9) |
| 알림 | `chat.notice`(`pa`의 백그라운드 명령 끝, 예약 작업 결과)는 답처럼 표시 |

- 서버에서 받은 텍스트는 `textContent`로만 렌더링합니다. (`innerHTML` 사용 금지)
- 토큰은 메모리에만 보관합니다.

---

## 20. 구현 순서와 완료 기준

| Phase | 구현 내용 | 완료 기준 |
|---|---|---|
| 1. 기반 | Gradle 프로젝트, `AgentProperties`(검증 포함), Flyway V1, 엔티티·리포지토리, Redis 리포지토리, Lua 스크립트, `SeqGenerator`, MySQL·Redis만 포함한 개발용 compose | 21.2의 R1~R5 통과 |
| 2. 모델 | 내부 도메인 타입, `ModelStrategy`, `SpringAiOpenAiModelStrategy`, `ModelRouter`(재시도) | 21.1의 M1~M3 통과, 실제 llama-server에 간단한 텍스트·도구 호출 요청 수동 확인 |
| 3. 루프 | `MessageJsonCodec`, `MessageService`(보정·윈도우), `AgentLoop`, `ToolDispatcher`(Tool 분기만), `OrchestratorService` | 21.3의 L1~L6 통과 |
| 4. 도구 | `AgentTool`, `ToolRegistry`, `ToolExecutor`, `ToolErrors`, `WorkspacePathResolver`, 파일 도구 4종 | 21.1의 T1~T6 통과 |
| 5. WebSocket | 핸드셰이크 인증, 프로토콜 처리, 세션 시작, `RunningSessions`, `ApprovalService`, `WsSender` | 21.4의 W1~W5 통과 |
| 6. Worker·복구 | `WorkerRegistry`, `WorkerService`, Worker 분기, `RecoveryRunner` | 21.3의 K1~K4 통과 |
| 7. SSH | `SshExecTool` | 21.1의 S1~S2 통과 |
| 8. 배포 | Dockerfile, 전체 compose, nginx, 웹 클라이언트, `.env.example`, README | `docker compose up` 후 브라우저에서 새 대화 → 텍스트 응답 → 파일 쓰기 승인 → 결과 응답까지 동작 |

---

## 21. 테스트

### 21.0 공통

- 이 장은 처음 구현의 테스트입니다. 이후 기능의 테스트 기준은 각 확장 설계서의 테스트 장에 있습니다(2026-11-18 기준 서버 404개, CLI 137개, background-schedule-design.md 머리말). CLI와 서버가 같은 규칙으로 판정하는 금지 명령·공백 허용 수정·이어 읽기는 `cli/test/fixtures/`의 사례 파일 하나로 두 쪽을 함께 검사합니다.
- 통합 테스트는 Testcontainers(`mysql:8.4`, `redis:7.4`)를 사용합니다.
- 루프·Worker 테스트는 실제 모델 대신 `FakeModelStrategy`를 사용합니다. 테스트에서 미리 정한 `ModelReply` 목록을 순서대로 반환하고, 받은 입력(history, tools)을 기록합니다.
- 테스트용 도구는 `FakeTool`(결과·지연·예외를 지정 가능)로 작성합니다.

### 21.1 단위 테스트

| ID | 대상 | 검증 내용 |
|---|---|---|
| M1 | ModelRouter | 등록되지 않은 모델 → MODEL_NOT_FOUND |
| M2 | ModelRouter | `ModelUnavailableException` 2회 후 성공 → 결과 반환, 3회 연속 → 예외 |
| M3 | SpringAiOpenAiModelStrategy | 내부 메시지 → Spring AI 메시지 변환 (연속 TOOL 묶음 포함) |
| T1 | WorkspacePathResolver | `../`, 절대 경로 → PATH_NOT_ALLOWED |
| T2 | WorkspacePathResolver | 작업 공간 밖을 가리키는 심볼릭 링크 → PATH_NOT_ALLOWED |
| T3 | FileEditTool | old_str 0회·2회 일치 → EDIT_MATCH_ERROR, 1회 → 치환 |
| T4 | FileReadTool | 최대 크기 초과 → FILE_TOO_LARGE, 줄 범위 읽기 |
| T5 | ToolExecutor | 지연 도구 → TIMEOUT 반환 및 실행 스레드 인터럽트 확인 |
| T6 | ToolExecutor | `ToolFailureException` → 해당 코드, 일반 예외 → FAILED |
| S1 | SshExecTool | 설정에 없는 host → HOST_NOT_ALLOWED |
| S2 | SshExecTool | 타임아웃 시 채널·세션 disconnect 호출 (JSch 객체 목 처리) |

### 21.2 Redis·DB 통합 테스트

| ID | 검증 내용 |
|---|---|
| R1 | add_worker → `["a"]`, 두 번째 추가 → `["a","b"]` |
| R2 | remove_worker로 마지막 항목 제거 → `"[]"` 저장 |
| R3 | 100개 스레드 동시 add 후 목록 크기 100 |
| R4 | seq 키가 없을 때 MySQL MAX(seq)=7이면 다음 seq = 8 |
| R5 | worker_call finish 후 TTL 설정 확인, 시작 상태에서는 TTL 없음 |

### 21.3 루프·Worker 시나리오 테스트

| ID | 시나리오 | 기대 결과 |
|---|---|---|
| L1 | 모델이 텍스트만 반환 | USER, ASSISTANT 2건 저장, 응답 텍스트 반환 |
| L2 | 도구 호출 1건 → 텍스트 | USER, ASSISTANT(tool_calls), TOOL, ASSISTANT 순서로 seq 1~4 저장 |
| L3 | 한 응답에 도구 호출 2건 | TOOL 2건이 호출 순서대로 저장, 두 번째 모델 호출 history에 모두 포함 |
| L4 | 잘못된 arguments JSON | TOOL 메시지 INVALID_ARGUMENTS, 루프 계속 진행 |
| L5 | 계속 도구만 호출 | max-steps 후 LOOP_LIMIT, 모든 tool_call에 TOOL 응답 존재 |
| L6 | 마지막 ASSISTANT의 tool_call 2건 중 1건만 TOOL 존재 | loadHistory가 누락 1건에 INTERRUPTED TOOL 메시지 저장 |
| K1 | 메인이 worker_file 호출, Worker가 도구 1회 후 텍스트 | 메인 TOOL 결과 = Worker 텍스트, worker_call DONE, workers_id 비어 있음, Worker 내부 메시지는 미저장 |
| K2 | Worker 타임아웃 | TOOL 결과 WORKER_FAILED, worker_call FAILED, workers_id 비어 있음 |
| K3 | Worker가 worker_* 도구 호출 | Worker 내부 TOOL 결과 UNKNOWN_TOOL |
| K4 | workers_id에 call_id가 남은 상태로 RecoveryRunner 실행 | worker_call FAILED, workers_id 비어 있음 |

### 21.4 WebSocket 통합 테스트

`StandardWebSocketClient`로 실제 연결해 검증합니다.

| ID | 검증 내용 |
|---|---|
| W1 | 잘못된 토큰 → 핸드셰이크 실패 |
| W2 | `session.start` 없이 `chat.send` → SESSION_NOT_STARTED |
| W3 | 텍스트 응답 시나리오 → `agent.status`(THINKING) 후 `chat.reply` 수신 |
| W4 | 처리 중 `chat.send` 재전송 → BUSY |
| W5 | 위험 도구 호출 → `tool.approval_request` 수신, 거절 응답 → TOOL 결과 REJECTED 저장 후 `chat.reply` 수신 |

---

## 22. 구현 규칙

- 의존성 주입은 생성자 주입만 사용합니다.
- 설정값은 `AgentProperties`로만 읽고, 코드에 상수로 박지 않습니다.
- JSON 처리는 Jackson 3(`tools.jackson.databind`)의 `ObjectMapper`/`JsonMapper` 빈을 사용합니다.
- 로그에 토큰, 비밀번호, SSH 개인키 내용, 파일 내용 전체를 남기지 않습니다. 도구 인자와 결과는 200자까지만 로그에 남깁니다.
- 공개 클래스와 공개 메서드에는 역할을 설명하는 짧은 Javadoc을 작성합니다.
- 테스트 이름은 `한글_시나리오_설명` 형식을 허용합니다.

---

## 부록 A. 기본 설계서 대비 보완 사항

상세 설계 과정에서 구현을 위해 추가·구체화한 항목입니다.

| 항목 | 내용 |
|---|---|
| 내부 도메인 타입 | 루프와 저장 계층에서 Spring AI 타입 대신 내부 타입(`AgentMessage` 등) 사용, Spring AI는 어댑터에 한정 |
| 공용 루프 엔진 | 메인 Orchestrator와 Worker가 `AgentLoop`를 공유하고, `LoopCallbacks`로 저장·분기·상태 알림만 다르게 처리 |
| 컨테이너 구성 | web, app(Orchestrator + Worker), llama, redis, mysql 5개 |
| web 역할 | nginx 정적 파일 제공 + `/ws/` 프록시. WebSocket은 app이 직접 처리 |
| worker_call | `error_message` 필드 추가, `order_type`은 `DELEGATE`로 정의 |
| orchestrator.used_time | 누적 요청 처리 시간(ms)으로 정의 |
| 이력 윈도우 | 최근 40개 메시지, USER 메시지 경계에서 시작 |
| 도구 결과 길이 제한 | 8000자 초과 시 잘라냄 |
| 인증 | 단일 사용자, 정적 토큰 쿼리 파라미터 |
| 초기 도구·Worker | 파일 도구 4종, `ssh_exec`, `worker_file`, `worker_server` |
