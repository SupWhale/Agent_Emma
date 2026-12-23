# Personal Agent

로컬 LLM(llama.cpp) 기반 단일 사용자용 개인 에이전트입니다.
브라우저, CLI(`pa`), Windows 데스크톱 앱은 WebSocket으로 서버와 통신하고, 서버의 Orchestrator가 모델 호출 → 도구 실행/Worker 위임을 텍스트 응답이 나올 때까지 반복합니다. 다른 AI 에이전트는 MCP로 작업을 맡깁니다.

문서는 종류별 폴더로 나눠 두었습니다. 전체 목록은 **[문서 지도](docs/README.md)** 에 있습니다.

| 폴더 | 문서 |
|---|---|
| [docs/guides/](docs/guides/) | **[사용 가이드](docs/guides/personal-agent-user-guide.md)**(웹·CLI·데스크톱 앱·MCP 사용법), [배포 가이드](docs/guides/personal-agent-deployment.md)(GitHub Actions + Tailscale, `production` 브랜치 자동 배포) |
| [docs/architecture/](docs/architecture/) | [상세 설계서](docs/architecture/personal-agent-detailed-design.md)(구성·세션별 기능 배치·요청 흐름·패키지·데이터·프로토콜), [구현 노트](docs/architecture/IMPLEMENTATION_NOTES.md)(설계와 다르게 했거나 설계에 없던 결정) |
| [docs/design/](docs/design/) | 기능별 확장 설계서: CLI, 대화 목록·MCP 서버, 스트리밍, 작업 호스트, 승인 안전장치, 도구 결과 보강, 기억·스킬·대화 검색, 루프 보강, 백그라운드 명령·예약 작업 |
| [docs/feedback/](docs/feedback/) | MCP 운영 피드백과 개선안, 실제 작업 지시문 |
| [docs/research/](docs/research/) | Hermes Agent·OpenClaw에서 가져올 만한 설계 후보 |

## 구성

| 서비스 | 역할 | 노출 |
|---|---|---|
| web (nginx) | 웹 클라이언트 정적 파일, `pa` 묶음(`/cli/`)·데스크톱 앱 설치 파일(`/app/`), `/ws/`·`/mcp` → app 프록시 | `8088` |
| app (Spring Boot 4.1, Java 21) | WebSocket, Orchestrator, Worker, Tool, MCP 서버와 작업 대기열, 예약 작업, 기억·스킬 | 내부 `9000` |
| llama (llama-server, CUDA) | 모델 추론 (OpenAI 호환 API) | 내부 `8080` |
| redis 7.4 | 세션, 워커 호출, 오케스트레이터 상태, MCP 작업·대기 목록, seq 카운터 | 내부 |
| mysql 8.4 | 대화, 기억, 예약 작업 저장 | 내부 |

구성도, 세션(웹·`pa`·MCP·예약)별 도구와 승인, 요청 흐름, 패키지 구조는 [상세 설계서 3·4장](docs/architecture/personal-agent-detailed-design.md)에 있습니다.

도구: `file_list`, `file_read`, `file_write`*, `file_edit`*, `ssh_exec`*, `memory`*(기억), `chat_search`·`chat_read`(지난 대화), `skill_view`(스킬이 있을 때) (*: 실행 전 승인 필요). CLI(`pa`)에서는 파일 도구가 내 PC에서 실행되고 `file_search`, `shell_exec`*, `process`(백그라운드 명령)가 더해집니다. 기억·스킬 사용법은 [사용 가이드 9장](docs/guides/personal-agent-user-guide.md)
Worker: `worker_file`(파일 작업), `worker_server`(원격 서버 작업)

## 실행 (Docker Compose)

사전 준비: Docker, NVIDIA GPU와 NVIDIA Container Toolkit

1. 환경 변수
   ```bash
   cp .env.example .env
   # AGENT_ACCESS_TOKEN, MYSQL_PASSWORD, MYSQL_ROOT_PASSWORD 등을 실제 값으로 변경
   # WEB_BIND_ADDRESS: 서버 Tailscale IP (tailscale ip -4). 웹은 이 주소와 127.0.0.1에만 열림
   ```
2. 모델 파일: 기본 모델은 Gemma 4 26B A4B입니다. GGUF 파일을 `models/`에 받고, 다른 양자화를 쓰면 `.env`의 `LLAMA_MODEL_FILE`을 바꿉니다.
   ```bash
   huggingface-cli download unsloth/gemma-4-26B-A4B-it-GGUF \
     gemma-4-26B-A4B-it-UD-Q4_K_M.gguf --local-dir models
   ```
3. SSH (선택, `ssh_exec` 사용 시)
   ```bash
   cp ~/.ssh/id_ed25519 secrets/ssh/id_ed25519          # 에이전트 전용 키 권장
   ssh-keyscan -H 192.168.0.10 > secrets/ssh/known_hosts  # 호스트 키 등록 (StrictHostKeyChecking=yes)
   ```
   접속 대상은 `app/src/main/resources/application.yml`의 `agent.tools.ssh.hosts`에 별칭으로 등록된 호스트만 허용됩니다.
4. 실행
   ```bash
   bash scripts/pack-cli.sh     # PC의 pa가 받아 갈 CLI 묶음 (dist/cli). compose up보다 먼저
   docker compose up -d --build
   ```
5. Tailscale을 켠 기기의 브라우저에서 `http://<WEB_BIND_ADDRESS>:8088` 접속 → 토큰 입력 후 연결 → 최근 대화를 눌러 이어가거나 **새 대화** → 메시지 전송. 다른 대화로 바꾸려면 **대화 목록**
6. 부팅 시 자동 시작: [배포 가이드 2.8](docs/guides/personal-agent-deployment.md)의 systemd 유닛 설치

파일 도구는 `workspace/` 디렉터리(컨테이너의 `/workspace`) 안에서만 동작합니다.
앱 로그는 `logs/app.log`에도 남아 배포 뒤에도 볼 수 있습니다(14일·1GB까지, [배포 가이드 9.1](docs/guides/personal-agent-deployment.md)).
`models/`, `workspace/`, `secrets/`, `logs/`, `.env`는 git에 포함되지 않습니다.

응답을 만들어지는 대로 받아 웹·CLI에 실시간으로 보여 주려면 `.env`에 `LLAMA_STREAM=true`를 넣습니다(기본 `false`, [배포 가이드 2.3](docs/guides/personal-agent-deployment.md)).

## CLI (`pa`)

Claude Code처럼 터미널에서 실행하고, **실행한 PC의 현재 디렉터리**에서 파일을 읽고 고치고 명령을 실행합니다. 모델은 서버(Gemma)를 사용합니다. macOS·Linux·Windows, Node.js 22 이상.

```bash
npm install -g http://<서버 Tailscale IP>:8088/cli/pa.tgz   # 엠마 서버에서 설치 (Windows도 동일, pa.cmd 생성)
pa login                    # 서버 주소(예: 100.x.x.x:8088, 포트 생략 시 8088)와 액세스 토큰(서버 .env의 AGENT_ACCESS_TOKEN) 저장 후 연결 확인
pa check                    # 연결이 안 될 때: 포트·토큰·Tailscale 중 무엇이 문제인지 알려줌
cd ~/my-project && pa       # 대화형 시작 (새 대화)
pa -p "테스트 실패 원인 찾아줘"   # 단발 실행
pa -c                       # 이 폴더의 마지막 대화 이어가기 (pa -c -p "…": 그 대화에 단발 요청)
pa chats                    # 이 폴더의 최근 대화 목록 (--all: 웹·MCP 포함 전체)
pa --resume                 # 목록에서 골라 이어가기 (pa --resume 42: 대화 42 바로 이어가기)
pa host                     # 작업 호스트: 다른 AI 에이전트가 MCP로 맡긴 작업을 이 폴더에서 실행 (아래 MCP)
```

- 대화 중에는 `/chats`(`/chats all`), `/resume`(번호를 생략하면 목록에서 선택), `/new`로 대화를 바꿉니다. 이어가면 직전 대화 6개를 보여줍니다.
- 파일 쓰기·수정, 셸 명령, `ssh_exec`는 기본으로 **매번 승인**을 묻습니다. `Shift+Tab`, `/mode ask|auto`, 승인 질문의 `[a]`, `--auto`로 **자동 허가**와 언제든 전환합니다.
- 자주 쓰는 셸 명령은 승인 질문의 `[w]`나 `pa approvals add "<명령>"`으로 이 폴더에서 **항상 허용**합니다(`pa approvals`로 보기·빼기). 루트·홈 폴더 통째 삭제, 디스크 포맷 같은 명령은 어떤 승인 방식에서도 실행하지 않습니다.
- 서버에서 설치한 `pa`는 시작할 때 서버의 버전과 비교해 다르면 백그라운드로 받고 다음 실행부터 새 버전으로 돕니다(`git pull` 불필요, [CLI 자동 업데이트 설계서](docs/design/cli-auto-update-design.md)). CLI를 고칠 때는 `npm install -g <저장소>/cli`로 저장소를 링크해 설치합니다(자동 업데이트 안 함).
- 작업은 실행한 디렉터리 밖으로 나갈 수 없습니다. Ctrl+C는 진행 중인 요청을 취소합니다.
- 셸 출력이 길어 잘리면 전체를 프로젝트의 `.pa/out/`에 저장해 엠마가 필요한 줄만 읽습니다(`.pa/`는 git에 잡히지 않음).
- 여러 줄을 붙여넣으면 줄바꿈이 `↵`로 보이며 한 줄로 묶이고, Enter를 눌러야 한 메시지로 보내집니다.
- 서버가 실시간 응답(`LLAMA_STREAM=true`)이면 대화형 CLI에 답이 만들어지는 대로 써집니다.
- 요청을 처리하는 중에 입력한 줄은 진행 중인 작업에 끼워 넣습니다. 오래 걸리는 빌드·테스트는 엠마가 백그라운드로 돌리고(`process`), 끝나면 화면과 대화에 알림이 남습니다.
- 프로젝트의 `.agents/skills/<이름>/SKILL.md`에 둔 작업 절차는 엠마가 스킬로 읽고 따릅니다([사용 가이드 9.2](docs/guides/personal-agent-user-guide.md)).
- 대화는 서버에 저장되어 웹에서도 볼 수 있습니다.
- 서버가 CLI 프로토콜(protocol 2)을 지원하는 버전으로 배포되어 있어야 합니다.
- 테스트: `cd cli && node --test`

## MCP (다른 AI 에이전트)

Claude Code·Codex 같은 다른 AI 에이전트가 MCP(`http://<서버 Tailscale IP>:8088/mcp`)로 엠마에게 작업을 맡기고, 엠마가 파일을 쓰거나 원격 명령을 실행하기 전에 승인·거절하며, 실제로 실행된 도구로 결과를 검증합니다.

```bash
# 서버 .env에 MCP_ACCESS_TOKEN을 넣고 docker compose up -d app 한 뒤, Claude Code를 쓰는 PC에서
claude mcp add --transport http --scope user emma http://<서버 Tailscale IP>:8088/mcp \
  --header "Authorization: Bearer <MCP_ACCESS_TOKEN>"
```

- 도구: `run_task`, `get_task`, `respond_approval`, `cancel_task`, `list_chats`, `get_chat_history`, `list_clients`, `schedule_task`, `list_schedules`, `delete_schedule`
- 작업은 기본으로 서버 작업 공간에서 실행됩니다. 내 PC의 프로젝트 폴더에서 `pa host`를 켜 두면 `run_task`의 `client`에 그 이름을 넣어 그 폴더에서 작업하게 할 수 있습니다(위험 작업은 맡긴 에이전트가 승인).
- 승인 요청에는 파일 변경 diff와 검토할 점(`warnings`)이 붙고, 실행해도 실패할 작업(없는 `old_str`, PowerShell 구문 오류)은 승인 전에 걸러집니다. 반복할 명령·경로는 `run_task`에서 미리 승인하고(`approve_commands`·`approve_paths`), 거절하면서 고쳐 다시 하게 할 수 있습니다(`retry`).
- 실행할 명령이 정해진 일은 `commands`로 주면 서버가 엠마의 모델 없이 순서대로 실행하고, 명령마다 `exit_code`와 출력 끝부분을 돌려줍니다. `stop_when`(정규식)에 맞는 줄이 나오면 바로 끝납니다. `server`를 주면 PC 대신 등록된 원격 서버에서 `ssh_exec`로 실행합니다.
- 정기 점검처럼 반복할 일은 `schedule_task`로 시간표(cron)를 등록하면 서버가 그 시각에 실행하고 결과를 그 예약의 대화에 알림으로 남깁니다. 예약 작업은 미리 승인한 범위만 실행합니다.
- `tools`로 작업에 쓸 도구를 고르고(`read-only`·`code`·`server` 묶음), `idempotency_key`로 다시 보낸 요청이 두 번 실행되지 않게 합니다. 서버가 재시작돼도 대기 중이던 작업은 이어 실행됩니다.
- 자세한 사용법: [사용 가이드 8장](docs/guides/personal-agent-user-guide.md)

## 개발

```bash
# MySQL, Redis만 실행 (127.0.0.1:3306, 6379)
docker compose -f docker-compose.dev.yml up -d

# 앱 실행 (모델 서버 주소와 작업 공간은 환경에 맞게 지정)
cd app
MYSQL_HOST=localhost MYSQL_USER=agent MYSQL_PASSWORD=agent REDIS_HOST=localhost \
AGENT_ACCESS_TOKEN=dev-token LLAMA_BASE_URL=http://localhost:8080 \
AGENT_TOOLS_WORKSPACEROOT=../workspace \
./gradlew bootRun
```

웹 클라이언트(`web/`)는 nginx 프록시를 전제로 같은 호스트의 `/ws/agent`에 연결합니다.

### 테스트

```bash
cd app
./gradlew test   # Docker 필요 (Testcontainers: mysql:8.4, redis:7.4)
```

루프·Worker·WebSocket 테스트는 실제 모델 대신 `FakeModelStrategy`를 사용합니다.
CLI는 `cd cli && node --test`입니다. GitHub Actions는 `production` push 때 앱 테스트(`deploy.yml`), `main`의 `cli/**` 변경 때 CLI 테스트(`cli-test.yml`)를 돌립니다.
실제 모델 서버와의 연동은 수동 테스트로 확인합니다.

```bash
MANUAL_MODEL_BASE_URL=http://<llama-host>:8080 MANUAL_MODEL_NAME=gemma-4-26b-a4b \
  ./gradlew test --tests '*SpringAiOpenAiModelStrategyManualTest'
```
