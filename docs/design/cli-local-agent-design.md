# CLI 로컬 에이전트 상세 설계서 (구현용)

> 기존 상세 설계서(`personal-agent-detailed-design.md`)를 확장하는 문서입니다. 여기 정의되지 않은 내용은 기존 설계서를 따릅니다.
> 기존 설계서의 0장(구현 에이전트 지침)을 그대로 적용합니다. 결정 사항은 `docs/architecture/IMPLEMENTATION_NOTES.md`에 기록합니다.
>
> **이후 추가 (2026-10-16 기준)**: 대화 목록·이어가기(`pa chats`, `-c`, `--resume`)는 chat-history-mcp-design.md, 실시간 표시(`client.features`·`chat.delta`)는 model-streaming-design.md 4.9, 작업 호스트(`pa host`, `host.register`, `pre_approved`)는 mcp-host-design.md에 있습니다. 이 문서의 프로토콜 표에는 요약만 더했습니다.
>
> **이후 추가 (2026-10-31 기준)**:
> - 승인 전 미리 확인(`tool.check`/`tool.check_result`: `file_edit`의 `old_str`, PowerShell 구문)과 `shell_exec` 결과의 앞·뒤 남기기: mcp-host-design.md 3.5와 머리말, `IMPLEMENTATION_NOTES.md`의 "엠마 피드백 반영"·"엠마 피드백 2차 반영". Windows PowerShell 5.1의 `PSModulePath` 처리도 "엠마 피드백 반영"에 있습니다.
>
> **이후 추가 (2026-11-18)**:
> - 되돌릴 수 없는 셸 명령의 금지(`BLOCKED`)와 위험 경고, 승인 질문의 `[w]`와 `pa approvals`(이 폴더에서 항상 허용), 로컬 승인을 묻는 동안의 `tool.approval_state`: [approval-safety-design.md](approval-safety-design.md).
> - 잘린 셸 출력의 `.pa/out/` 저장, `file_read` 이어 읽기, 덮어쓰기 전 읽기 확인(`NOT_READ`), `file_edit` 공백 허용 맞추기, 구문 검사: [tool-results-design.md](tool-results-design.md).
> - 프로젝트 스킬(`.agents/skills/*/SKILL.md`를 `session.start`·`host.register`의 `skills`로 보냄), `pa chats --search`: [memory-skills-design.md](memory-skills-design.md). 기억(`memory`)과 지난 대화 검색(`chat_search`·`chat_read`)은 서버 도구라 `pa`에서도 서버에서 실행됩니다.
> - 요청 중에 Enter로 보낸 줄을 `chat.steer`로 끼워 넣기: [loop-control-design.md](loop-control-design.md) 6장.
> - `shell_exec`의 `yield_sec`(백그라운드로 넘기기), `process` 도구(`list`·`poll`·`log`·`kill`), 끝나면 `process.exited` 알림: [background-schedule-design.md](background-schedule-design.md) 2장.
> - 6.1의 구조는 2026-11-18 코드에 맞췄습니다.

## 1. 개요

### 1.1 목표

Claude Code·Codex처럼 **터미널에서 실행하고, CLI를 실행한 PC의 현재 디렉터리에서 작업하는** 에이전트를 제공합니다.

- 모델 추론과 에이전트 루프는 기존 서버(Gemma 4, Orchestrator)가 담당합니다.
- 파일 읽기·쓰기·검색과 셸 명령 실행은 **CLI가 실행 중인 PC에서** 수행합니다.
- 대화는 기존과 같이 서버 DB에 저장되며, 웹 클라이언트는 그대로 동작합니다.

### 1.2 핵심 아이디어: 도구 실행 위치 분리

현재는 모든 도구가 서버에서 실행됩니다. 이 설계는 세션마다 **도구별 실행 위치(SERVER / CLIENT)** 를 두고, CLIENT 도구 호출은 WebSocket으로 CLI에 실행을 요청한 뒤 결과를 받아 모델에 전달합니다.

| 세션 유형 | file_* , file_search, shell_exec | ssh_exec | worker_* |
|---|---|---|---|
| web (기존) | SERVER (`/workspace`) — shell_exec, file_search 없음 | SERVER | SERVER (내부 도구는 같은 규칙) |
| cli (신규) | **CLIENT (CLI 실행 디렉터리)** | SERVER | SERVER (내부 도구는 같은 규칙) |

```mermaid
sequenceDiagram
    participant U as 사용자 (터미널)
    participant C as CLI (pa)
    participant S as 서버 (Orchestrator)
    participant M as llama (Gemma 4)
    U->>C: "README 고쳐줘"
    C->>S: chat.send
    S->>M: 이력 + 도구 정의
    M-->>S: tool_call file_edit
    S->>C: tool.execute (file_edit, arguments)
    C->>U: diff 미리보기 + 승인 요청 (위험 도구)
    U-->>C: y
    C->>C: 로컬 파일 수정
    C->>S: tool.result
    S->>M: TOOL 결과 포함 재호출
    M-->>S: 텍스트 응답
    S->>C: chat.reply
```

### 1.3 범위

- 서버: 프로토콜 확장, 클라이언트 도구 실행 게이트웨이, 세션별 도구 라우팅, 요청 취소, CLI용 시스템 프롬프트, Flyway V2
- CLI: Node.js 단일 패키지(`cli/`), 대화형 REPL과 단발 실행, 로컬 도구 6종, 로컬 승인, 설정 파일

### 1.4 범위 외

- 토큰 단위 스트리밍 (기존과 동일하게 최종 응답 단위). 이후 추가: 서버가 스트리밍이면 대화형 CLI는 `chat.delta`로 답을 실시간 표시(model-streaming-design.md 4.9)
- 셸 명령 샌드박스 (승인으로만 통제, 3.4 참고)
- `.gitignore` 해석 (고정 제외 목록만 사용)
- 여러 CLI의 동시 접속 제어 (세션은 연결 단위로 독립)

---

## 2. 주요 결정

| 항목 | 결정 | 이유 |
|---|---|---|
| CLI 언어 | Node.js 22 이상, 외부 의존성 없음 | 내장 `WebSocket`, `readline`, `child_process`로 충분. 설치가 `npm i -g`로 끝남 |
| 명령 이름 | `pa` | 짧고 기존 명령과 충돌 가능성이 낮음 |
| 작업 루트 | CLI 실행 디렉터리 (`--root`로 변경 가능) | Claude Code와 같은 사용 방식 |
| 도구 정의 소유 | 서버 | 프롬프트·스키마를 서버 배포로 일관되게 관리. 클라이언트는 지원 목록만 선언 |
| 위험 도구 승인 | CLIENT 도구는 **CLI가 로컬에서 승인** | 실제 실행 주체가 최종 통제. diff 미리보기 가능. 서버가 오작동해도 승인 없이 로컬 변경 불가 |
| 연결 끊김 | 진행 중인 cli 요청은 즉시 취소 | 클라이언트 도구를 실행할 수 없으므로 계속 진행할 의미가 없음 |
| 접속 경로 | Tailscale 경유 `ws://<서버>:8088/ws/agent` | 기존 nginx 그대로 사용. 전송 구간은 Tailscale이 암호화 |
| 승인 모드 | `ask`(매번 물어보기) / `auto`(자동 허가) 두 가지, 실행 중 언제든 전환 | 기본은 `ask`. 반복 작업 때만 `auto`로 전환 |
| 대화 저장 | CLI 대화도 서버 DB에 저장 | 웹·CLI 어디서든 이어가기 가능 |
| 지원 OS | macOS, Linux, **Windows** | Windows는 PowerShell로 명령 실행 (6.8) |

---

## 3. 프로토콜 확장 (protocol 2)

기존 메시지는 그대로 유지합니다. 아래 필드·메시지를 추가합니다. 웹 클라이언트는 변경 없이 동작해야 합니다.

### 3.1 session.start 확장

```json
{
  "type": "session.start",
  "chat_id": null,
  "model": null,
  "client": {
    "type": "cli",
    "version": "0.1.0",
    "protocol": 2,
    "tools": ["file_list", "file_read", "file_write", "file_edit", "file_search", "shell_exec"],
    "workspace": { "name": "my-project", "os": "darwin", "shell": "/bin/zsh" }
  }
}
```

- `client`가 없으면 `type=web`으로 간주합니다 (기존 웹 클라이언트 호환).
- `client.type`은 `web` 또는 `cli`. 그 외 값, `protocol`이 2가 아닌 cli → `INVALID_MESSAGE`
- `tools` 중 서버의 클라이언트 도구 카탈로그(5.1)에 있는 이름만 채택합니다. 모르는 이름은 무시합니다.
- `workspace.name`은 디렉터리 이름만 보냅니다(전체 경로 미전송). 시스템 프롬프트에 사용합니다. 각 문자열은 100자로 자릅니다.
- 이후 추가: `workspace.key`(작업 폴더 식별 키, chat-history-mcp-design.md 3장), `features`(받겠다고 선언한 선택 기능. 지금은 `"chat.delta"`만. 대화형 TTY일 때만 보냄, model-streaming-design.md 4.9). `features`는 웹 클라이언트(`type: "web"`)도 보냅니다.

### 3.2 session.started 확장

```json
{
  "type": "session.started",
  "session_id": "…", "chat_id": 42, "model": "local",
  "client_tools": ["file_list", "file_read", "file_write", "file_edit", "file_search", "shell_exec"],
  "limits": { "max_output_chars": 8000, "approval_timeout_sec": 300 }
}
```

- `client_tools`: 서버가 채택한 클라이언트 도구. CLI는 이 목록 밖의 `tool.execute`를 거부합니다.
- `limits.max_output_chars`: CLI가 결과를 잘라서 보낼 기준 (`agent.tools.max-output-chars`)

### 3.3 신규 메시지

**서버 → 클라이언트**

| type | 필드 | 설명 |
|---|---|---|
| `tool.execute` | `execution_id`, `tool_name`, `arguments`(원본 문자열), `dangerous`(bool), `timeout_sec` | 로컬 도구 실행 요청 |
| `tool.cancel` | `execution_id` | 실행 중단 요청 (서버 타임아웃, 요청 취소) |
| `tool.activity` | `tool_name`, `arguments`, `location`(`server`) | 서버에서 실행되는 도구 표시용 (선택 표시) |
| `chat.delta` | `draft_id`, `text` | (이후 추가) 만들어지고 있는 답의 조각. `features`에 `chat.delta`를 선언한 경우만. 최종 답은 `chat.reply` (model-streaming-design.md 4.9) |
| `host.registered`, `host.task` | mcp-host-design.md 3.2 | (이후 추가) 작업 호스트(`pa host`) 전용 |

- (이후 추가) `tool.execute`의 `pre_approved: true`는 작업 호스트가 `caller` 승인 방식일 때 서버가 이미 승인받았다는 표시입니다. 대화형 CLI는 이 표시를 믿지 않고 위험 도구를 항상 직접 묻습니다(mcp-host-design.md 3.3).
- (이후 추가) `agent.status`의 `detail`에 진행 상황(`답변 작성 중 · 1,234자` 등)이 들어올 수 있습니다. CLI는 `라벨: detail`로 표시합니다.

**클라이언트 → 서버**

| type | 필드 | 설명 |
|---|---|---|
| `tool.result` | `execution_id`, `result`(string) 또는 `error`{`code`, `message`} | 실행 결과 |
| `chat.cancel` | 없음 | 진행 중인 요청 취소 (Ctrl+C) |
| `host.register` | mcp-host-design.md 3.1 | (이후 추가) 작업 호스트 등록. `session.start` 대신 보냄 |

예시:

```json
{"type":"tool.execute","execution_id":"e7c1…","tool_name":"file_edit","arguments":"{\"path\":\"README.md\",\"old_str\":\"foo\",\"new_str\":\"bar\"}","dangerous":true,"timeout_sec":310}
{"type":"tool.result","execution_id":"e7c1…","result":"{\"replaced\":1}"}
{"type":"tool.result","execution_id":"e7c1…","error":{"code":"REJECTED","message":"사용자가 승인하지 않았습니다"}}
```

- `timeout_sec` = 도구 실행 타임아웃 + (위험 도구면 승인 대기 시간). CLI는 이 시간 안에 승인과 실행을 모두 마쳐야 합니다.
- 서버는 `error`를 `ToolErrors.of(code, message)`로 변환해 TOOL 메시지로 저장합니다. `code`는 영문 대문자·밑줄 32자 이내만 허용하고, 아니면 `FAILED`로 바꿉니다.
- `tool.result`의 `result`가 문자열이 아니거나 `execution_id`가 이 세션의 대기 중 실행이 아니면 무시합니다(로그만).

### 3.4 ErrorCode·도구 오류 코드 추가

| 구분 | 코드 | 상황 |
|---|---|---|
| ErrorCode | `CANCELLED` | `chat.cancel` 또는 cli 연결 종료로 요청이 취소됨 |
| 도구 오류 | `CLIENT_TIMEOUT` | `timeout_sec + agent.client-tools.response-grace` 안에 `tool.result`가 오지 않음 |
| 도구 오류 | `CLIENT_DISCONNECTED` | 실행 대기 중 CLI 연결이 끊김 |
| 도구 오류 (CLI가 보냄) | `PATH_NOT_ALLOWED`, `FILE_NOT_FOUND`, `FILE_TOO_LARGE`, `EDIT_MATCH_ERROR`, `INVALID_ARGUMENTS`, `REJECTED`, `TIMEOUT`, `FAILED`, `UNKNOWN_TOOL`, `CANCELLED` | 기존 의미와 동일. `CANCELLED`는 `tool.cancel`로 중단됨 |

---

## 4. 설정

```yaml
agent:
  prompts:
    main: classpath:prompts/main-system.md
    cli: classpath:prompts/main-cli.md          # 신규
  client-tools:                                 # 신규
    response-grace: 10s       # timeout_sec 이후 결과를 기다리는 여유
    approval-timeout: 5m      # CLI 로컬 승인 대기 최대 시간
    file-timeout: 15s
    search-timeout: 30s
    shell-timeout: 120s
```

- `AgentProperties`에 `ClientTools` record와 `Prompts.cli`를 추가하고 기존 규칙대로 검증합니다.

---

## 5. 서버 설계

### 5.1 ClientToolCatalog (`tool/client/service/ClientToolCatalog.java`)

클라이언트 도구 정의를 서버 코드로 관리합니다.

```java
public record ClientToolSpec(String name, String description, String inputSchema,
                             boolean dangerous, Duration timeout) {}
```

| 이름 | 위험 | 인자 | 결과 (CLI 반환) | 타임아웃 |
|---|---|---|---|---|
| file_list | 아니오 | `path`(선택, 기본 ".") | `[{"name","type","size"}]` | file |
| file_read | 아니오 | `path`(필수), `offset_line`, `limit_lines` | 파일 내용 | file |
| file_write | 예 | `path`, `content` (필수) | `{"written_bytes":N}` | file |
| file_edit | 예 | `path`, `old_str`, `new_str` (필수) | `{"replaced":1}` | file |
| file_search | 아니오 | `pattern`(필수, 정규식), `path`(선택), `glob`(선택, 예: `*.java`), `max_results`(선택, 기본 100, 최대 500) | `{"matches":[{"path","line","text"}],"truncated":bool}` | search |
| shell_exec | 예 | `command`(필수), `timeout_sec`(선택, 최대 shell-timeout) | `{"exit_code","stdout","stderr"}` | shell |

- 이름은 서버 파일 도구와 같게 둡니다. 모델·프롬프트가 웹/CLI 구분 없이 같은 이름을 쓰게 하기 위함입니다.
- 설명(description)에는 "CLI를 실행한 사용자 PC의 프로젝트 디렉터리 기준"임을 명시합니다.

### 5.2 세션 도구 구성 (`orchestrator/dto/SessionTools.java`)

`SessionContext`에 `ClientInfo client`(type, tools, workspace) 필드를 추가하고, 세션 시작 시 아래를 계산해 보관합니다.

```java
public record SessionTools(
        List<ToolDefinition> mainDefinitions,      // 모델에 노출할 메인 도구 목록
        Map<String, ToolRoute> routes) {            // 도구 이름 → SERVER / CLIENT
    public enum ToolRoute { SERVER, CLIENT }
}
```

- web: 기존과 동일 (`ToolRegistry` 전체 + worker). 모든 route = SERVER
- cli: (서버 도구 − 채택된 클라이언트 도구와 이름이 같은 것) + 채택된 클라이언트 도구 + worker. 채택된 클라이언트 도구 route = CLIENT
  - 결과적으로 cli 세션의 서버 도구는 `ssh_exec`만 남습니다.
- Worker 도구 목록: worker 설정의 `tools` 이름을 같은 route 규칙으로 해석합니다. 해당 이름이 cli 세션에서 CLIENT면 클라이언트 정의를 사용합니다. (worker_file → 로컬 파일 작업)
- cli 세션의 worker 설정 `tools`에 `file_search`, `shell_exec`는 포함하지 않습니다(설정 변경 없음).

### 5.3 ClientToolGateway (`tool/client/service/ClientToolGateway.java`)

`ApprovalService`와 같은 구조로 대기 중 실행을 관리합니다.

```java
public String execute(String sessionId, ClientToolSpec spec, ToolCallRequest call);   // 예외 없이 결과/ToolErrors 반환
public void complete(String sessionId, String executionId, JsonNode resultOrError);    // tool.result 수신
public void failAll(String sessionId, String code, String message);                    // 연결 종료
```

`execute` 처리:

1. 세션 미연결이면 즉시 `CLIENT_DISCONNECTED`
2. `execution_id`(UUID)와 `CompletableFuture<String>` 등록
3. `timeoutSec = spec.timeout + (spec.dangerous ? approval-timeout : 0)` 로 `tool.execute` 전송
4. `future.get(timeoutSec + response-grace)` 대기
   - 타임아웃 → `tool.cancel` 전송, `CLIENT_TIMEOUT`
   - 인터럽트 → `tool.cancel` 전송, 인터럽트 상태 복구, `INTERRUPTED`
5. `finally`에서 맵 제거

### 5.4 ToolDispatcher 변경

기존 처리 순서의 2단계(도구 조회) 앞에 route 분기를 넣습니다.

1. worker 분기 (기존)
2. **route가 CLIENT면**: 인자 JSON 파싱(실패 시 `INVALID_ARGUMENTS`) → `onStatus(TOOL_RUNNING, name)` → `clientToolGateway.execute(...)` 결과 반환. **서버 승인 단계를 거치지 않습니다** (CLI가 승인).
3. 이하 기존 SERVER 처리 (cli 세션의 `ssh_exec`는 기존대로 `tool.approval_request` 사용)

- `DispatchContext`에 `SessionTools`를 넣고, `allowedTools` 검사는 route 맵 기준으로 바꿉니다.
- cli 세션에서 SERVER 도구가 실행되면 `tool.activity`를 보냅니다(표시용).

### 5.5 요청 취소와 연결 종료

`RunningSessions`를 `Map<String, Future<?>>`로 바꿔 실행 중인 요청 Future를 보관합니다.

- `chat.cancel` 수신: 실행 중이면 `future.cancel(true)` → 루프 인터럽트. 응답 처리 쪽에서 취소를 구분해 `error(CANCELLED)` 전송.
- 연결 종료(`afterConnectionClosed`):
  - 기존: `approvalService.rejectAll`
  - 추가: `clientToolGateway.failAll(sessionId, "CLIENT_DISCONNECTED", …)`
  - 추가: **cli 세션이면** 실행 중인 요청 `cancel(true)`
- 중단으로 TOOL 응답이 빠진 tool_call은 기존 `loadHistory` 보정(INTERRUPTED)으로 처리됩니다.

### 5.6 시스템 프롬프트 (`prompts/main-cli.md`)

`{workspace_name}`, `{os}`, `{shell}`을 세션 시작 시 치환합니다.

```text
당신은 사용자의 PC에서 동작하는 코딩·작업 에이전트입니다.
작업 디렉터리는 사용자 PC의 "{workspace_name}" 프로젝트입니다. (OS: {os}, 셸: {shell})

- 사용자가 사용한 언어로 답변합니다.
- 파일 경로는 프로젝트 루트 기준 상대 경로를 사용합니다.
- 수정 전에는 반드시 file_read로 현재 내용을 확인하고, 변경은 file_edit로 필요한 부분만 바꿉니다. 새 파일에만 file_write를 사용합니다.
- 코드 위치를 모르면 file_search로 먼저 찾습니다.
- shell_exec는 빌드·테스트·상태 확인처럼 필요한 경우에만 사용하고, 삭제·배포 등 되돌리기 어려운 명령은 사용자가 요청한 경우에만 실행합니다.
- 도구 결과에 error가 있으면 원인을 확인하고 다른 방법을 시도하거나 사용자에게 설명합니다. REJECTED는 다시 시도하지 않습니다.
- 작업을 마치면 변경한 파일과 결과를 간결하게 보고합니다.
- 원격 서버 작업은 ssh_exec 또는 worker_server를 사용합니다.
```

### 5.7 DB (Flyway `V2__chat_client.sql`)

```sql
ALTER TABLE chat
    ADD COLUMN client_type    VARCHAR(20)  NULL,
    ADD COLUMN workspace_name VARCHAR(100) NULL;
```

- 새 대화 생성 시 기록합니다. 컬럼 추가만 하므로 이전 버전으로 롤백해도 동작합니다(배포 가이드 7장).
- 기존 chat_id 이어가기는 client_type과 무관하게 허용합니다.

---

## 6. CLI 설계 (`cli/`)

### 6.1 구조

```text
cli/
├─ package.json            # "bin": {"pa": "bin/pa.js"}, "engines": {"node": ">=22"}, 의존성 없음
├─ bin/pa.js               # 진입점, 인자 파싱
├─ src/
│  ├─ config.js            # 설정 파일·환경 변수
│  ├─ session.js           # WebSocket 세션: 메시지 송수신·재연결, 요청 흐름, 로컬 도구 실행, 메시지 라우팅
│  ├─ connect.js           # pa check: 핸드셰이크만 시도해 연결 실패 원인 구분 (이후 추가)
│  ├─ input.js             # 입력 줄, 여러 줄 붙여넣기 묶기 (이후 추가)
│  ├─ ui.js                # 출력, 상태 표시, 프롬프트 입력
│  ├─ approval.js          # 로컬 승인 (diff·명령 미리보기, 위험 경고), ask/auto 모드, [w] 항상 허용
│  ├─ allowlist.js         # 항상 허용 목록 approvals.json, pa approvals (approval-safety-design.md 4장)
│  ├─ skills.js            # 프로젝트 .agents/skills 원문 읽기 (memory-skills-design.md 5.2)
│  ├─ resume.js            # pa chats, --resume 목록·이력 표시 (chat-history-mcp-design.md 3.5)
│  ├─ host.js              # pa host (mcp-host-design.md 5장)
│  ├─ platform.js          # OS별 셸·설정 경로·프로세스 종료 (6.8)
│  └─ tools/
│     ├─ index.js          # 도구 등록·실행 디스패치, 결과 자르기
│     ├─ args.js           # 인자 확인
│     ├─ errors.js         # 도구 오류 (서버 ToolErrors와 같은 코드)
│     ├─ paths.js          # 루트 경로 제한 (realpath)
│     ├─ files.js          # file_list/read/write/edit, 읽은 파일 기록(NOT_READ)
│     ├─ readwindow.js     # file_read 이어 읽기 (서버 FileWindow와 같은 규칙)
│     ├─ editmatch.js      # file_edit 공백 허용 맞추기 (서버 EditMatch와 같은 규칙)
│     ├─ syntax.js         # JSON·Python 구문 검사 (tool-results-design.md 4.3)
│     ├─ search.js         # file_search (.pa 제외)
│     ├─ shell.js          # shell_exec, yield_sec
│     ├─ processes.js      # 백그라운드 명령과 process 도구, 끝 알림 (background-schedule-design.md 2장)
│     ├─ outputs.js        # 잘린 셸 출력을 .pa/out/에 저장 (서버 OutputSpill과 같은 규칙)
│     ├─ risk.js           # 셸 명령의 금지·위험 경고 (서버 CommandRisk와 같은 규칙, PowerShell·cmd 포함)
│     ├─ limit.js          # 출력 앞·뒤 남기기 (서버 TextLimit과 같은 규칙)
│     ├─ diff.js           # 승인 미리보기 diff (서버 TextDiff와 같은 규칙)
│     └─ check.js          # 승인 전 미리 확인 tool.check (mcp-host-design.md 3.5)
└─ test/                   # node:test. fixtures/의 사례 파일은 서버 테스트와 함께 씀
```

### 6.2 실행 방법

```bash
pa                          # 현재 디렉터리에서 대화형 시작 (새 대화)
pa --resume 42              # 기존 대화 이어가기
pa -p "테스트 돌리고 실패 원인 알려줘"   # 단발 실행: 최종 응답 출력 후 종료
pa --root ../other          # 작업 루트 지정
pa login                    # 서버 주소·토큰 저장
```

| 옵션 | 설명 |
|---|---|
| `-p, --print <prompt>` | 단발 실행. `ask` 모드에서 승인이 필요하면 거절 처리 (`--auto`와 함께 쓰면 자동 허가) |
| `--resume <chat_id>` | 대화 이어가기 |
| `--root <dir>` | 작업 루트 (기본: 현재 디렉터리) |
| `--auto` | `auto` 모드(자동 허가)로 시작. 기본은 `ask` |
| `--shell <path>` | shell_exec에 사용할 셸 지정 (6.8) |
| `--server <url>` | 서버 주소 일회성 지정 |

### 6.3 설정

- 파일: macOS·Linux `~/.config/personal-agent/config.json`(권한 600), Windows `%APPDATA%\personal-agent\config.json`(사용자 프로필 권한)
  ```json
  { "server": "ws://100.x.x.x:8088/ws/agent", "token": "…", "shell": null }
  ```
- 환경 변수 `PA_SERVER`, `PA_TOKEN`이 파일보다 우선합니다.
- 토큰은 화면·로그에 출력하지 않습니다. `shell_exec` 자식 프로세스 환경에서 `PA_TOKEN`을 제거합니다.

### 6.4 대화형 UI

```text
$ pa
personal-agent · my-project · chat 42 · 승인: 매번 물어보기 (Shift+Tab 전환)
> 테스트 실패하는 거 고쳐줘
⠋ 생각 중…
● file_search  pattern="assertEquals" glob="*.java"   → 12건
● file_read    src/test/FooTest.java                   → 84줄
● file_edit    src/main/Foo.java
  ┌ diff ─────────────────────────────
  │ -    return a - b;
  │ +    return a + b;
  └───────────────────────────────────
  승인할까요? [y] 승인 / [n] 거절 / [a] 지금부터 자동 허가 › y
● shell_exec   ./gradlew test                          → exit 0
테스트가 통과하도록 Foo.add의 연산자를 수정했습니다. …
>
```

- 입력: Enter 전송 (`readline` 기반). 줄 끝 `\`·Alt+Enter 줄바꿈은 구현하지 않았습니다. 여러 줄은 붙여넣기로 넣습니다: 줄바꿈 바로 뒤에 입력이 30ms 안에 이어지면 붙여넣기로 보고 `↵`로 한 줄에 묶으며, Enter를 눌러야 한 메시지(`↵`→`\n`)로 보냅니다(`src/input.js`, IMPLEMENTATION_NOTES "여러 줄 붙여넣기"). 입력 묶음 경계의 UTF-8은 이어서 해석합니다.
- 상태: `agent.status`를 스피너 한 줄로 표시(`detail`이 있으면 `라벨: detail`). `TOOL_RUNNING`은 도구 줄(`●`)로 남김
- (이후 추가) 실시간 답(`chat.delta`): 그 자리에 이어 쓰고, 쓰는 동안 스피너를 그리지 않음. 다른 출력 전에는 줄을 끝냄. 최종 답이 실시간으로 쓴 내용과 같으면 다시 쓰지 않음
- 슬래시 명령: `/new`(새 대화), `/resume <id>`, `/chat`(현재 chat_id), `/mode <ask|auto>`(승인 모드 전환), `/help`, `/exit`
- Ctrl+C: 요청 중이면 `chat.cancel` 전송 후 실행 중인 로컬 도구 중단. 입력 대기 중이면 한 번 더 눌러 종료
- 서버 쪽 승인(`tool.approval_request`, ssh_exec 등)도 같은 y/n 프롬프트로 처리합니다.
- 서버 텍스트는 그대로 출력합니다(마크다운 렌더링 없음). 제어 문자(ESC 등)는 제거 후 출력합니다.

### 6.5 로컬 승인 (`approval.js`)

- 위험 도구(`dangerous=true`)는 실행 전 반드시 로컬 승인을 받습니다. 서버의 `dangerous` 값과 무관하게 **CLI 자체 목록**(file_write, file_edit, shell_exec)도 위험으로 취급합니다(둘 중 하나라도 위험이면 승인).
- 미리보기
  - file_edit: 대상 파일을 읽어 일치 여부 확인 후 해당 부분 diff (일치 0회·2회 이상이면 승인 없이 `EDIT_MATCH_ERROR` 반환)
  - file_write: 신규면 내용 앞 40줄, 기존 파일이면 diff 요약(줄 수 변화 + 앞부분)
  - shell_exec: 명령 전체, 작업 디렉터리
- 거절 → `REJECTED`. `timeout_sec` 안에 응답이 없으면 → `REJECTED`
- **승인 모드** (CLI 프로세스 단위, 서버에 저장하지 않음)

  | 모드 | 동작 |
  |---|---|
  | `ask` (기본) | 위험 도구(file_write, file_edit, shell_exec, 서버의 ssh_exec)를 **매번** 물어봅니다 |
  | `auto` | 묻지 않고 실행합니다. 도구 줄에 `(자동 허가)`를 표시하고, 미리보기(diff·명령)는 그대로 출력합니다 |

- 언제든 전환할 수 있습니다.
  - 입력 대기 중: `Shift+Tab` 또는 `/mode ask|auto`
  - 요청 처리 중: `Shift+Tab` (다음 승인부터 적용)
  - 승인 프롬프트에서: `[a]` → 이번 건 승인 + 이후 `auto`
  - 시작 시: `--auto`
- `auto`로 바뀔 때마다 한 줄 경고를 출력하고, 헤더·프롬프트 앞에 현재 모드를 항상 표시합니다(`[auto]`).
- 모드 전환은 오직 사용자 입력으로만 바뀝니다. 서버 메시지로 모드를 바꿀 수 없습니다.
- `auto` 모드에서 요청이 `REQUEST_TIMEOUT`(요청 제한 시간 30분)이나 `LOOP_LIMIT`(단계 한도 10)으로 끝나면 `pa`가 끊긴 이유를 담은 이어하기 요청(`[pa 자동 이어하기] …`, 대화에 사용자 메시지로 남음)을 자동으로 보냅니다(`src/autocontinue.js`). 서버는 끊긴 도구 호출을 `INTERRUPTED`로 채워 두므로 이어서 처리할 수 있습니다. 단발 실행(`-p --auto`)도 같습니다.
  - 답이 진행 여부·선택을 묻고 끝나면(코드 블록을 뺀 마지막 세 문장에 서버 `ChangeClaimDetector`와 같은 질문 표현) 그 답을 보여 주고 "직접 정해 이어 가되 되돌리기 어려운 작업은 하지 말고 보고하라"는 이어하기를 보냅니다. 그 바로 뒤에 진척 없이 또 물으면 멈춥니다.
  - 진척: 그 요청에서 `pa`가 위험 도구(`file_write`·`file_edit`·`shell_exec`)를 실행했는지(`Session.changedInRequest`). 진척 없이 연속 5번(`MAX_AUTO_CONTINUE`)이거나 입력 하나에 모두 20번(`MAX_AUTO_CONTINUE_TOTAL`)이면 멈추고 이유를 한 줄 알립니다. 묻지 않는 답·취소·다른 오류가 오거나 `ask`로 바뀌어도 멈춥니다.

### 6.6 로컬 도구 (`tools/`)

**경로 제한 (`paths.js`)**: 서버 `WorkspacePathResolver`와 같은 규칙

- 절대 경로, `..` 탈출 → `PATH_NOT_ALLOWED`
- 대상 또는 존재하는 가장 가까운 상위 경로의 `realpath`가 루트의 `realpath` 안이어야 함 (심볼릭 링크 탈출 차단)

**파일 도구**: 서버 파일 도구와 같은 인자·결과·오류 코드. `file_read` 최대 1MB.

**file_search**

- 루트(또는 `path`) 아래를 재귀 탐색, 제외: `.git`, `node_modules`, `build`, `dist`, `target`, `.gradle`, `.idea`, `.venv`, `__pycache__`
- 2MB 초과 파일, 바이너리 파일(앞 8KB에 NUL 포함) 건너뜀
- `glob`은 파일 이름 기준 단순 와일드카드(`*`, `?`)
- 결과 줄 텍스트는 200자로 자름. `max_results` 도달 시 중단하고 `truncated: true` 표시

**shell_exec**

- macOS·Linux: `spawn(shell, ['-c', command], { cwd: root, detached: true })`, 셸 기본값 `$SHELL` → 없으면 `/bin/sh`
- Windows: 6.8 참고
- stdout·stderr를 각각 `max_output_chars`까지만 보관
- 타임아웃·`tool.cancel`·Ctrl+C → 프로세스 트리 종료
  - macOS·Linux: 프로세스 그룹에 `SIGTERM`, 2초 후 `SIGKILL` (`process.kill(-pid)`)
  - Windows: `taskkill /PID <pid> /T /F`
- 표준 입력은 닫습니다(대화형 명령은 즉시 EOF).

**공통**

- `client_tools`에 없는 도구, 같은 `execution_id` 중복 → `UNKNOWN_TOOL` / 무시
- 결과 문자열이 `max_output_chars`를 넘으면 잘라서 `\n...[truncated N chars]` 추가
- 예상하지 못한 예외는 `FAILED`로 반환하고 CLI는 계속 동작

### 6.7 연결

- 연결 끊김 시 진행 중인 로컬 도구를 중단하고, 3초 간격 최대 5회 재연결 → 성공하면 같은 `chat_id`로 `session.start` (새 세션)
- 끊긴 동안 서버의 요청은 취소되었으므로(5.5) 사용자에게 "요청이 중단되었습니다. 다시 입력하세요"를 표시

### 6.8 Windows 지원 (`platform.js`)

| 항목 | macOS·Linux | Windows |
|---|---|---|
| 셸 | `$SHELL -c` (없으면 `/bin/sh`) | `pwsh`(PowerShell 7)이 있으면 사용, 없으면 `powershell.exe`. 인자: `-NoLogo -NoProfile -NonInteractive -Command <command>` |
| 출력 인코딩 | UTF-8 | 명령 앞에 `[Console]::OutputEncoding=[Text.Encoding]::UTF8;`를 붙여 UTF-8로 받음 |
| 프로세스 종료 | 프로세스 그룹 시그널 | `taskkill /T /F` |
| 설정 경로 | `~/.config/personal-agent/` | `%APPDATA%\personal-agent\` |
| 실행 파일 | `npm i -g`가 `pa` 생성 | `npm i -g`가 `pa.cmd`/`pa.ps1` 생성 |
| `session.start` | `os: "darwin"/"linux"`, `shell: "/bin/zsh"` | `os: "win32"`, `shell: "powershell"` 또는 `"pwsh"` |

- `--shell`·설정의 `shell`로 다른 셸(예: Git Bash `bash.exe`)을 지정할 수 있습니다. 이름이 `bash`/`sh`로 끝나면 `-c` 방식으로 실행합니다.
- 서버 프롬프트(5.6)는 `{os}`, `{shell}`을 보고 명령 문법을 맞추도록 안내합니다. ("Windows/PowerShell이면 PowerShell 문법을 사용합니다" 문장 추가)

**경로 (Windows 추가 규칙)**

- 절대 경로로 간주해 거부: 드라이브 경로(`C:\…`, `C:/…`), 드라이브 상대(`C:foo`), UNC(`\\server\share`), `\\?\` 접두사
- 모델이 보내는 `/` 구분자를 허용하고, 결과로 보내는 경로는 항상 `/`로 통일합니다.
- 루트 포함 여부 비교는 `fs.realpathSync.native` 결과를 소문자로 바꿔 비교합니다(대소문자 무시). 정션(junction)도 realpath로 해석되어 차단됩니다.

**줄바꿈 (모든 OS 공통, Windows에서 주로 발생)**

- `file_read`: CRLF를 LF로 바꿔 반환합니다.
- `file_edit`: LF로 정규화한 내용에서 `old_str`을 찾고, 저장할 때 원래 파일의 줄바꿈(CRLF/LF)을 유지합니다.
- `file_write`: 기존 파일이 CRLF면 CRLF로, 신규 파일은 LF로 씁니다.
- `file_search`: 줄 끝의 `\r`을 제거한 뒤 매칭합니다.

**터미널**

- Windows Terminal·PowerShell 7은 ANSI 색상을 지원합니다. `process.stdout.isTTY`가 아니거나 `NO_COLOR`가 있으면 색상·스피너를 끕니다.
- `Shift+Tab`은 Windows Terminal에서도 같은 키 입력(`ESC [ Z`)으로 들어옵니다. 인식되지 않는 터미널에서는 `/mode`를 사용합니다.

---

## 7. 보안

| 위험 | 대응 |
|---|---|
| 모델(또는 서버)이 로컬에서 임의 명령 실행 | 기본 `ask` 모드에서 위험 도구는 매번 로컬 승인. `auto` 전환은 사용자 입력으로만 가능하고 항상 화면에 표시 |
| 프로젝트 밖 파일 접근 | 루트 기준 realpath 제한. 심볼릭 링크 탈출 차단 |
| 토큰 유출 | 설정 파일 600 권한(Windows는 사용자 프로필 폴더), 출력·로그 미노출, 자식 프로세스 환경에서 제거 |
| 평문 전송 | Tailscale 경유 접속 권장(전 구간 암호화). LAN 직접 접속은 신뢰 네트워크에서만 |
| 터미널 이스케이프 주입 | 서버·도구 출력의 제어 문자 제거 후 출력 |
| 셸 명령 자체의 위험 | 샌드박스 없음(범위 외). 명령 전문을 승인 화면에 그대로 표시 |

---

## 8. 모델 운용 참고

- 코딩 작업은 컨텍스트 사용량이 큽니다. 현재 llama `-c 16384`와 이력 40개, 도구 결과 8000자 제한에서는 큰 파일 여러 개를 다루기 어렵습니다.
- CLI 구현 후 실제 사용량을 보고 `-c`를 늘리는 것(VRAM 허용 범위)과 `agent.history.max-messages` 조정을 검토합니다. 이 설계의 구현 범위에는 포함하지 않습니다.

---

## 9. 구현 순서와 완료 기준

| Phase | 구현 내용 | 완료 기준 |
|---|---|---|
| C1. 서버 프로토콜 | session.start/started 확장, `ClientInfo`, `SessionTools`, `ClientToolCatalog`, `ClientToolGateway`, ToolDispatcher route 분기, `tool.result` 처리, `main-cli.md`, 설정 추가 | X1~X6 통과, 기존 테스트 전부 통과 |
| C2. 서버 취소·종료 | `RunningSessions` Future 보관, `chat.cancel`, cli 연결 종료 시 취소, `CANCELLED`, Flyway V2, Worker route | X7~X10 통과 |
| C3. CLI 로컬 도구 | `paths`, `files`, `search`, `shell`, `platform`, 결과 자르기, CLI 테스트 CI(`.github/workflows/cli-test.yml`: ubuntu·macos·windows 매트릭스, `cli/**` 변경 시) | P1~P5, P9~P10이 세 OS에서 통과 |
| C4. CLI 세션·UI | 설정·login, 연결·재연결, REPL, 단발 실행, 로컬 승인·미리보기, 승인 모드 전환, 슬래시 명령, Ctrl+C | P6~P8 통과(세 OS), 로컬 서버(가짜 모델)와 수동 시나리오 확인 |
| C5. 배포·문서 | README(CLI 설치·사용), 배포 가이드 갱신, `production` 배포 | 실제 서버 + Gemma 4로 "파일 검색 → 읽기 → 수정 승인 → 테스트 실행" 시나리오 동작 |

## 10. 테스트

### 10.1 서버 (기존 Testcontainers + FakeModelStrategy, TestWsClient로 CLI 흉내)

| ID | 시나리오 | 기대 결과 |
|---|---|---|
| X1 | cli `session.start` | `session.started.client_tools`에 채택 목록, 모델 도구 목록에 클라이언트 정의 + ssh_exec + worker만 존재 |
| X2 | 모델이 file_read 호출 | 클라이언트가 `tool.execute` 수신, `tool.result` 응답 → TOOL 메시지 result 저장, `chat.reply` |
| X3 | 클라이언트가 `error` 응답 | TOOL result = `{"error":"PATH_NOT_ALLOWED",…}`, 잘못된 code는 `FAILED` |
| X4 | 클라이언트 무응답 | `tool.cancel` 수신, TOOL result `CLIENT_TIMEOUT` (테스트 설정으로 짧은 타임아웃) |
| X5 | 위험 클라이언트 도구 | `tool.approval_request` 없이 `tool.execute`(`dangerous:true`) 수신 |
| X6 | 다른 세션·모르는 `execution_id`의 `tool.result` | 무시, 대기 중 실행에 영향 없음 |
| X7 | `chat.cancel` | `error(CANCELLED)`, 다음 `chat.send` 정상 처리, 누락 tool_call은 다음 요청에서 INTERRUPTED 보정 |
| X8 | `tool.execute` 대기 중 연결 종료 | 요청 취소, 서버 실행 중 요청 없음 (`RunningSessions` 비어 있음) |
| X9 | cli 세션에서 worker_file 호출 | Worker 내부 file_list가 `tool.execute`로 클라이언트에 전달 |
| X10 | cli 세션 ssh_exec | 기존 `tool.approval_request` 흐름, `tool.activity` 수신 |
| — | 기존 W1~W5 | 웹 세션 동작 변경 없음 |

### 10.2 CLI (`node --test`)

| ID | 대상 | 검증 내용 |
|---|---|---|
| P1 | paths | `..`, 절대 경로, 루트 밖 심볼릭 링크, 대상 없는 링크 → PATH_NOT_ALLOWED |
| P2 | files | file_edit 0회·2회 → EDIT_MATCH_ERROR, 1회 치환. file_read 크기 초과·줄 범위 |
| P3 | search | 제외 디렉터리·바이너리 건너뜀, glob, max_results 도달 시 truncated |
| P4 | shell | 타임아웃 시 자식의 자식 프로세스까지 종료, 출력 자르기, 환경에 PA_TOKEN 없음 |
| P5 | tools/index | client_tools 외 도구 → UNKNOWN_TOOL, 예외 → FAILED, 결과 자르기 |
| P6 | approval | `ask`: 거절·시간 초과 → REJECTED 후 미실행, 단발 실행 기본 거절. `auto`: 묻지 않고 실행. 처리 중 모드 전환이 다음 승인부터 적용. `[a]` 선택 시 이후 `auto` |
| P7 | session | 가짜 WebSocket 서버로 tool.execute → tool.result 왕복, tool.cancel 시 실행 중단 |
| P8 | ui | 서버 텍스트의 ESC 제어 문자 제거, `NO_COLOR`·비 TTY에서 색상 끔 |
| P9 | paths (Windows) | `C:\x`, `C:x`, UNC, `\\?\` → PATH_NOT_ALLOWED, 대소문자만 다른 루트 경로 허용, 결과 경로 `/` 구분자 |
| P10 | files·shell (Windows) | CRLF 파일 file_edit 후 CRLF 유지, PowerShell 명령 UTF-8 출력(한글), taskkill로 하위 프로세스 종료 |

---

## 11. 확정된 결정

| 항목 | 결정 |
|---|---|
| 명령 이름 | `pa` |
| shell_exec | 포함 |
| 승인 | 위험 도구는 기본 `ask`(매번 물어보기), `auto`(자동 허가)로 언제든 전환 가능 (6.5) |
| CLI 대화 저장 | 서버 DB에 저장 (웹에서도 열람·이어가기 가능) |
| 지원 OS | macOS, Linux, Windows (6.8) |
