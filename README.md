# Agent Emma

개인 서버에서 돌아가는 1인용 AI 에이전트 **엠마**입니다.
웹·터미널·데스크톱 앱에서 대화하면 엠마가 파일을 읽고 고치고 명령을 실행하고, Claude Code 같은 다른 AI 에이전트에게서는 MCP로 작업을 받습니다.
모델(Gemma 4 26B A4B)도 llama.cpp로 같은 서버에서 돌리므로 외부 LLM API 없이 동작합니다.

![웹 채팅에서 엠마에게 파일을 만들고 고치게 한 대화](docs/images/web-chat.png)

<sub>웹 채팅에서 파일을 만들고 고치게 한 실제 대화입니다. 답 아래의 ✎ 줄은 모델의 말이 아니라 서버가 기록한 실제 변경입니다.</sub>

## 주요 기능

- **여러 클라이언트, 하나의 서버**: 웹, 터미널 CLI `pa`, Windows 데스크톱 앱이 같은 WebSocket 프로토콜로 서버에 붙습니다. 대화는 모두 서버에 저장됩니다.
- **모델은 서버에서, 도구는 내 PC에서**: `pa`와 데스크톱 앱에서는 파일·셸 도구가 실행한 PC의 폴더 안에서 돌고, 서버는 모델 호출과 대화 관리를 맡습니다.
- **에이전트 루프**: 모델이 도구를 부르면 실행하거나 하위 에이전트(Worker)에 맡기고, 텍스트 답이 나올 때까지 반복합니다. 답은 만들어지는 대로 스트리밍하고, 진행 중에 입력한 말은 하던 작업에 끼워 넣습니다.
- **승인 안전장치**: 파일 쓰기·셸·SSH 명령은 실행 전에 승인을 받습니다(파일 변경은 diff, 명령은 위험 경고를 함께 보여 줌). 루트 삭제·디스크 포맷 같은 명령은 어떤 승인 모드에서도 실행하지 않고, 파일 도구는 작업 폴더 밖으로 나가지 못합니다.
- **MCP 서버**: 다른 에이전트가 `run_task`로 맡긴 작업을 대기열에서 실행합니다. 맡긴 쪽이 승인·거절하고 실제 실행 기록으로 결과를 검증합니다. 내 PC에서 `pa host`를 켜 두면 그 폴더에서 작업합니다.
- **예약 작업·백그라운드 명령**: cron 시간표로 정기 작업을 돌립니다. `pa`에서 오래 걸리는 빌드·테스트는 백그라운드로 돌리고, 끝나면 대화에 알립니다.
- **기억·스킬·지난 대화 검색**: 장기 기억을 DB에 두고, 프로젝트의 `.agents/skills/<이름>/SKILL.md`에 적은 절차를 스킬로 따르며, 지난 대화를 찾아 읽습니다.

![터미널의 pa가 실패하는 테스트의 원인을 찾아 고친 세션](docs/images/pa-cli.png)

<sub>터미널의 `pa`에게 실패하는 테스트를 고치게 한 실제 세션입니다. 파일·셸 도구는 내 PC의 폴더에서 실행되고, 셸 명령과 파일 수정은 하나하나 승인을 받습니다.</sub>

## 구조

```mermaid
flowchart LR
    Browser["웹 브라우저"] -->|WebSocket| Web["web (nginx :8088)"]
    PC["pa · 데스크톱 앱 (내 PC)<br/>파일·셸 도구 실행"] -->|WebSocket| Web
    Host["pa host (내 PC)<br/>MCP 작업 실행"] -->|WebSocket| Web
    Agent["다른 AI 에이전트<br/>(Claude Code 등)"] -->|MCP| Web
    Web -->|/ws/ · /mcp 프록시| App["app (Spring Boot)<br/>Orchestrator · Worker · Tool<br/>MCP 작업 대기열 · 예약 실행기"]
    App -->|OpenAI 호환 API| Llama["llama (llama-server, GPU)"]
    App --> Redis[("Redis<br/>세션 · 작업 상태")]
    App --> MySQL[("MySQL<br/>대화 · 기억 · 예약")]
    App -->|SSH| Remote["원격 서버"]
```

- 클라이언트와 서버는 STOMP 없이 JSON 메시지로 된 자체 WebSocket 프로토콜로 통신합니다. PC 도구는 서버가 그 PC의 클라이언트(`pa`, 데스크톱 앱, `pa host`)에 `tool.execute`를 보내 실행합니다.
- 밖으로는 nginx의 8088 포트만 열고, 그마저 서버의 Tailscale IP와 127.0.0.1에만 바인딩합니다.

요청 한 건은 이렇게 처리됩니다.

1. 세션 종류(웹·`pa`·MCP 작업·예약 작업)가 시스템 프롬프트, 쓸 도구와 실행 위치, 승인 받을 곳을 정합니다.
2. Orchestrator가 대화 이력을 컨텍스트에 맞춰 모델을 부르고, 모델이 요청한 도구를 차례로 실행합니다. 하위 작업은 같은 루프 엔진으로 도는 Worker에 맡깁니다.
3. 위험한 도구는 먼저 미리 확인(금지 명령, 위험 경고, diff)한 뒤 승인을 받아 실행합니다.
4. 메시지는 단계마다 MySQL에 저장하고, 텍스트 답에는 실제로 실행한 도구 수·변경·실패를 붙여 보냅니다.

세션별 도구·승인 배치와 패키지 구조는 [상세 설계서 3·4장](docs/architecture/personal-agent-detailed-design.md)에 있습니다.

## 설계에서 신경 쓴 점

**모델의 말보다 실행 기록을 믿습니다.**
운영해 보니 로컬 모델은 고쳤다고 말만 하거나, 할 일만 말하고 멈추거나, 코드를 파일 대신 답에 적는 일이 있었습니다. 루프가 이런 답을 감지해 다시 묻고(`ChangeClaimDetector`, `NextActionDetector`, `CodeAnswerDetector`), 모든 답에 실제로 실행한 도구·변경·실패를 붙입니다. MCP 작업 결과에도 실행한 명령과 `exit_code`가 담겨, 맡긴 에이전트가 보고를 검증할 수 있습니다.

**승인 전에 서버가 먼저 확인합니다.**
실행해도 실패할 작업(없는 `old_str`, PowerShell 구문 오류)은 승인을 묻기 전에 걸러 돌려주고, 검토할 점(위험한 명령, 통째로 덮어쓰는 파일 등)은 승인 창에 경고로 붙입니다. 금지 명령은 실제로 실행하는 쪽이 판정하고(`shell_exec`는 PC의 `pa`, `ssh_exec`는 서버), 승인을 기다린 시간은 요청 제한 시간에서 뺍니다(`RequestClocks`). → [승인 안전장치 설계](docs/design/approval-safety-design.md)

![기존 파일을 통째로 덮어쓰려는 file_write에 경고가 붙은 승인 창](docs/images/web-approval.png)

<sub>앞의 대화 두 번째 요청에서 엠마가 파일 전체를 다시 쓰려 하자, 서버가 "일부만 바꾸는 것이면 file_edit가 맞습니다"라는 경고를 승인 창에 붙였습니다.</sub>

**재시작해도 작업이 이어집니다.**
MCP 작업의 상태와 대기 목록은 Redis에 둡니다. 동시 실행 한도를 넘는 작업은 기다렸다 실행하고, 서버가 다시 뜨면 대기 중이던 작업을 이어 실행합니다. 같은 `idempotency_key`로 다시 보낸 요청은 한 번만 실행합니다. → [루프 보강 설계](docs/design/loop-control-design.md)

**작은 컨텍스트와 프롬프트 캐시를 아낍니다.**
기억·스킬 목록은 세션을 시작할 때 한 번 만들어 그 세션의 모든 요청에 같은 글자로 붙이므로, llama-server의 프롬프트 캐시가 유지됩니다(`PromptSnapshots`). 이력이 컨텍스트를 넘으면 오래된 대화를 빼되 요청과 쓴 도구를 한 줄씩 남기고(`ContextFitter`), 잘린 긴 셸 출력은 `.pa/out/`에 저장해 필요한 줄만 다시 읽게 합니다. → [기억·스킬 설계](docs/design/memory-skills-design.md), [도구 결과 보강 설계](docs/design/tool-results-design.md)

**모델 없이 테스트합니다.**
루프·Worker·WebSocket 시나리오는 실제 모델 대신 미리 정한 응답을 돌려주는 `FakeModelStrategy`로 테스트하고, MySQL·Redis 연동은 Testcontainers로 확인합니다. CLI는 Ubuntu·macOS·Windows에서, 데스크톱 앱은 Ubuntu·Windows에서 GitHub Actions로 테스트합니다.

**실사용 피드백으로 고쳐 나갑니다.**
다른 AI 에이전트가 MCP로 엠마에게 실제 작업을 맡긴 기록을 [운영 피드백](docs/feedback/)으로 남겼습니다. 거기서 나온 승인 부담, 지어낸 분석, 덜 실행, 긴 출력 옮겨 적기 같은 문제를 승인 전 미리 확인, 미리 승인(`approve_commands`·`approve_paths`), 고쳐 다시 하기(`retry`), 모델 없이 명령만 실행하는 `commands`·`stop_when`, 코드만 적은 답 되묻기로 고쳤습니다. 설계와 다르게 구현한 결정은 [구현 노트](docs/architecture/IMPLEMENTATION_NOTES.md)에 날짜와 함께 남깁니다.

## 기술 스택

| 영역 | 기술 |
|---|---|
| 서버 | Java 21(가상 스레드), Spring Boot 4.1, Spring AI 2.0(OpenAI 호환 모델 클라이언트, MCP 서버), Spring WebSocket, Spring Data JPA·Flyway, JSch |
| 저장소 | MySQL 8.4(대화·기억·예약 작업), Redis 7.4(세션·오케스트레이터 상태·MCP 작업 대기열) |
| 모델 | llama.cpp `llama-server`(CUDA), Gemma 4 26B A4B(GGUF) |
| 클라이언트 | 웹(정적 HTML/JS), CLI `pa`(Node.js 22+, 외부 의존성 없음), Windows 데스크톱 앱(Electron) |
| 운영 | Docker Compose, nginx, Tailscale, GitHub Actions, systemd |
| 테스트 | JUnit 5, Testcontainers, `node:test` |

## 실행하기

사전 준비: Docker, NVIDIA GPU와 NVIDIA Container Toolkit, Tailscale

```bash
cp .env.example .env    # AGENT_ACCESS_TOKEN, MySQL 비밀번호, WEB_BIND_ADDRESS(서버 Tailscale IP: tailscale ip -4) 등을 설정
huggingface-cli download unsloth/gemma-4-26B-A4B-it-GGUF \
  gemma-4-26B-A4B-it-UD-Q4_K_M.gguf --local-dir models
bash scripts/pack-cli.sh    # PC의 pa가 받아 갈 CLI 묶음(dist/cli). compose up보다 먼저
docker compose up -d --build
```

Tailscale에 연결된 기기의 브라우저에서 `http://<WEB_BIND_ADDRESS>:8088`에 접속해 토큰을 넣고 대화를 시작합니다. 다른 양자화 모델, 실시간 응답(`LLAMA_STREAM`), `ssh_exec`용 SSH 키, 부팅 시 자동 시작, GitHub Actions 자동 배포는 [배포 가이드](docs/guides/personal-agent-deployment.md)에 있습니다.

### CLI (`pa`)

Claude Code처럼 터미널에서 실행하고, 실행한 폴더에서 파일을 읽고 고치고 명령을 실행합니다. macOS·Linux·Windows에서 동작합니다.

```bash
npm install -g http://<서버 Tailscale IP>:8088/cli/pa.tgz   # 서버에서 설치 (이후 자동 업데이트)
pa login                        # 서버 주소와 액세스 토큰 저장
cd ~/my-project && pa           # 이 폴더에서 대화 시작
pa -p "테스트 실패 원인 찾아줘"     # 단발 실행
pa -c                           # 이 폴더의 마지막 대화 이어가기
pa host                         # 작업 호스트: MCP로 맡긴 작업을 이 폴더에서 실행
```

### 다른 에이전트에서 (MCP)

```bash
# 서버 .env에 MCP_ACCESS_TOKEN을 넣은 뒤, Claude Code를 쓰는 PC에서
claude mcp add --transport http --scope user emma http://<서버 Tailscale IP>:8088/mcp \
  --header "Authorization: Bearer <MCP_ACCESS_TOKEN>"
```

도구: `run_task`, `get_task`, `respond_approval`, `cancel_task`, `list_chats`, `get_chat_history`, `list_clients`, `schedule_task`, `list_schedules`, `delete_schedule`

웹·CLI·데스크톱 앱·MCP의 자세한 사용법은 [사용 가이드](docs/guides/personal-agent-user-guide.md)에 있습니다.

## 개발과 테스트

```bash
docker compose -f docker-compose.dev.yml up -d    # MySQL·Redis만 (127.0.0.1:3306, 6379)

cd app
MYSQL_HOST=localhost MYSQL_USER=agent MYSQL_PASSWORD=agent REDIS_HOST=localhost \
AGENT_ACCESS_TOKEN=dev-token LLAMA_BASE_URL=http://localhost:8080 \
AGENT_TOOLS_WORKSPACEROOT=../workspace \
./gradlew bootRun
```

웹 클라이언트(`web/`)는 nginx 프록시를 전제로 같은 호스트의 `/ws/agent`에 연결합니다.

| 대상 | 테스트 명령 | 비고 |
|---|---|---|
| 서버 | `cd app && ./gradlew test` | Docker 필요 (Testcontainers: MySQL 8.4, Redis 7.4) |
| CLI | `cd cli && node --test` | |
| 데스크톱 앱 | `cd desktop && npm ci && npm test` | |

| 워크플로 | 실행 시점 | 내용 |
|---|---|---|
| `deploy.yml` | `production` push | 서버 테스트 → Tailscale·SSH로 서버에 배포. 데스크톱 앱이 바뀌었으면 설치 파일을 빌드해 서버에 올림 |
| `cli-test.yml` | `main` push·PR (`cli/` 변경) | CLI 테스트 (Ubuntu·macOS·Windows) |
| `desktop-test.yml` | `main` push·PR (`desktop/`, `cli/src/` 변경) | 데스크톱 앱 테스트 (Ubuntu·Windows) |

실제 모델 서버와의 연동은 수동 테스트로 확인합니다.

```bash
MANUAL_MODEL_BASE_URL=http://<llama-host>:8080 MANUAL_MODEL_NAME=gemma-4-26b-a4b \
  ./gradlew test --tests '*SpringAiOpenAiModelStrategyManualTest'
```

## 저장소 구조

```
app/       Spring Boot 서버: WebSocket, Orchestrator·Worker, 도구, MCP 서버, 예약 작업
cli/       터미널 클라이언트 pa (Node.js, 외부 의존성 없음)
desktop/   Windows 데스크톱 앱 (Electron, cli/src를 복사해 씀)
web/       웹 채팅 클라이언트 (정적 HTML/JS)
docker/    nginx 설정
scripts/   CLI 묶음 만들기, 배포, systemd 유닛
docs/      가이드, 상세 설계서, 기능별 설계서, 구현 노트, 운영 피드백
```

## 문서

전체 목록은 [문서 지도](docs/README.md)에 있습니다.

| 폴더 | 문서 |
|---|---|
| [docs/guides/](docs/guides/) | [사용 가이드](docs/guides/personal-agent-user-guide.md)(웹·CLI·데스크톱 앱·MCP 사용법), [배포 가이드](docs/guides/personal-agent-deployment.md)(서버 설정, GitHub Actions + Tailscale 자동 배포) |
| [docs/architecture/](docs/architecture/) | [상세 설계서](docs/architecture/personal-agent-detailed-design.md)(구성·요청 흐름·패키지·데이터·프로토콜), [구현 노트](docs/architecture/IMPLEMENTATION_NOTES.md)(설계와 다르게 했거나 설계에 없던 결정) |
| [docs/design/](docs/design/) | 기능별 설계서: CLI, 대화 목록·MCP 서버, 스트리밍, 작업 호스트, 승인 안전장치, 도구 결과 보강, 기억·스킬·대화 검색, 루프 보강, 백그라운드 명령·예약 작업, CLI 자동 업데이트, 데스크톱 앱 |
| [docs/feedback/](docs/feedback/) | MCP 운영 피드백과 개선안, 실제 작업 지시문 |
| [docs/research/](docs/research/) | 다른 에이전트 플랫폼(Hermes Agent·OpenClaw) 조사와 적용 후보 |
