# MCP 작업의 PC 지정 (작업 호스트) 상세 설계서 (구현용)

> `chat-history-mcp-design.md`(MCP 서버)와 `cli-local-agent-design.md`(CLI 로컬 도구)를 확장합니다. 여기 정의되지 않은 내용은 두 설계서를 따릅니다.
> 기존 상세 설계서 0장(구현 에이전트 지침)을 그대로 적용하고, 결정 사항은 `docs/architecture/IMPLEMENTATION_NOTES.md`에 기록합니다.
>
> **구현 상태 (2026-10-15)**: H1~H4 구현 완료. H5(운영 서버와 실제 Claude Code로 확인)가 남았습니다. 설계와 다르게 한 부분은 `IMPLEMENTATION_NOTES.md`의 "MCP 작업의 PC 지정".
>
> **운영 사용 (2026-10-17~20)**: Windows PC의 `pa host`에서 Claude Code가 맡긴 작업(파일 쓰기·셸 명령을 Claude가 승인)을 실제로 실행했습니다(`06_엠마_피드백.md`, `08_엠마_피드백_2.md`). 9.3의 A2·A4에 해당하고, A1(Mac)·A3(작업 중 Ctrl+C)은 따로 기록되지 않았습니다.
>
> **추가 (2026-10-17)**: 운영 피드백(`06_엠마_피드백.md`)에 따라 승인 전 미리 확인(`tool.check`, 3.5)을 더했습니다. MCP 쪽 변경(미리 승인, `retry`, `since`, 반복 한도)은 `IMPLEMENTATION_NOTES.md`의 "엠마 피드백 반영"과 사용 가이드 8.4.
>
> **추가 (2026-11-18)**:
> - `tool.check`의 금지 명령(`BLOCKED`)과 위험 경고, `result.always_allowed`(PC의 항상 허용 목록이면 caller에서도 요청자 승인 없이 실행), `host.registered.features`와 `tool.approval_state`(local 승인 시간을 작업 제한 시간에서 뺌): [approval-safety-design.md](approval-safety-design.md).
> - 잘린 셸 출력은 그 PC 프로젝트의 `.pa/out/`에 저장하고 `tool_calls[].output_file`로 알림: [tool-results-design.md](tool-results-design.md).
> - `host.register`의 `skills`(프로젝트 `.agents/skills`)와 `list_clients`의 `skills`, 호스트 작업 프롬프트에 붙는 스킬 목록: [memory-skills-design.md](memory-skills-design.md) 3·5장.
> - 서버 재시작 뒤 이어 실행하는 대기 작업은 호스트가 다시 연결될 때까지 60초 기다림. `run_task`의 `tools`는 호스트가 선언한 도구와의 교집합: [loop-control-design.md](loop-control-design.md) 3·5장.
> - 호스트의 `process` 도구와 `shell_exec`의 `yield_sec`, 끝나면 그 작업의 대화에 `process.exited` 알림. 예약 작업은 caller면 미리 승인한 것만 실행: [background-schedule-design.md](background-schedule-design.md).
>
> **추가 (2026-10-20)**: 운영 피드백(`08_엠마_피드백_2.md`)에 따라 `run_task`의 `commands`(서버가 모델 없이 호스트에 차례로 `shell_exec`를 보냄), `stop_when`, `tool_calls`의 `exit_code`·출력 끝부분을 더했습니다. 호스트 프로토콜은 그대로이고, `pa`의 `shell_exec` 결과가 출력의 앞·뒤를 남기며 결과 JSON이 한도 안에 들게 바뀌었습니다. `IMPLEMENTATION_NOTES.md`의 "엠마 피드백 2차 반영"과 사용 가이드 8.4.

## 1. 개요

### 1.1 배경

MCP로 받은 작업은 웹 요청과 같은 방식으로 처리되어, 파일 도구가 **서버 작업 공간**에서만 실행됩니다(`chat-history-mcp-design.md` 2장 "MCP 작업 도구 위치: 서버, CLI가 연결되어 있지 않음"). 그래서 사용자 PC에서 Claude Code를 쓰다가 엠마에게 작업을 맡겨도, 엠마는 그 PC의 프로젝트를 볼 수 없습니다.

반면 CLI(`pa`) 세션에는 서버가 파일·셸 도구를 사용자 PC에서 실행시키는 통로(`tool.execute` / `tool.result`)가 이미 있습니다. 이 설계는 그 통로를 MCP 작업에도 열어, **작업을 맡기는 쪽이 실행할 PC를 지정**할 수 있게 합니다.

### 1.2 목표

| 목표 | 기준 |
|---|---|
| MCP 작업을 지정한 PC의 프로젝트 폴더에서 실행 | `run_task(client: "이름")`이면 파일·셸 도구가 그 PC에서 실행 |
| 어떤 PC가 연결되어 있는지 확인 | MCP 도구 `list_clients` |
| 위험 작업은 지금처럼 감독 | 기본: 작업을 맡긴 에이전트가 승인(`respond_approval`). 선택: PC 앞의 사람이 직접 승인 |
| PC에서 엠마가 하는 일이 보이고 언제든 멈출 수 있음 | `pa host` 화면에 작업 시작·끝, 도구 줄, 상태 줄. Ctrl+C로 종료 |
| 켜 둔 PC·폴더에서만 | `pa host`를 실행한 동안만 등록. 프로젝트 폴더 밖 파일 접근 불가(기존 제한) |

### 1.3 범위

- WebSocket: 호스트 등록(`host.register`/`host.registered`), 작업 알림(`host.task`), `tool.execute`의 `pre_approved`
- 서버: 호스트 목록(`HostRegistry`), 호스트 작업의 도구 구성·실행 위치·승인, 연결 끊김·재연결, 상태 전달, 프롬프트
- MCP: `list_clients`, `run_task`의 `client`, `get_task`의 `client`, 안내 문구
- CLI: `pa host`
- 사용 가이드

### 1.4 범위 외

- 대화형 `pa` 세션이 MCP 작업을 받는 것 (전용 `pa host`만)
- 한 호스트에서 여러 작업 동시 실행, 한 호스트가 여러 폴더를 맡는 것
- `pa host`의 서비스 등록(launchd·systemd·Windows 서비스). 필요하면 사용자가 직접 설정
- 호스트별 토큰. 호스트는 기존 웹·CLI 토큰(`AGENT_ACCESS_TOKEN`)으로 연결
- 웹 화면의 호스트 표시

---

## 2. 주요 결정

| 항목 | 결정 | 이유 |
|---|---|---|
| 작업을 받는 쪽 | 전용 프로세스 `pa host` | 사람과 대화 중인 `pa`에 다른 에이전트의 도구 실행·승인 질문이 끼어들면 혼란스러움 |
| 등록 방식 | `session.start`와 별개인 `host.register` (대화를 만들지 않음) | 호스트 연결은 대화가 아님. 재연결 때마다 빈 대화가 쌓이지 않게 |
| PC 지정 | 호스트 이름. 기본 `<컴퓨터 이름>-<폴더 이름>`, `--name`으로 지정 | 작업을 맡기는 에이전트가 `list_clients`에서 읽고 고를 수 있음. 작업 폴더 키(해시)는 그쪽에서 계산할 수 없음 |
| 같은 이름 | 같은 폴더(작업 폴더 키가 같음)면 새 연결로 교체, 다른 폴더면 거절 | 재연결은 자연스럽게 이어지고, 서로 다른 PC·폴더가 같은 이름으로 서로 밀어내지 않게 |
| 위험 작업 승인 | 호스트를 켤 때 선택. **기본 `caller`**: 서버가 MCP 승인(요청자의 `respond_approval` 또는 서버의 `auto-approve-tools`)을 받은 뒤 `pre_approved: true`로 보내고, 호스트는 그것만 실행. **`local`**: 호스트 터미널에서 사람이 승인 | 기본값은 MCP 설계의 감독 방식(요청자 승인)과 같음. CLI는 원래 서버를 믿지 않고 위험 도구를 항상 직접 묻기 때문에, 서버의 승인을 믿을지는 PC 쪽에서 명시적으로 고르게 함 |
| 서버 정책 | `approval-mode: deny`는 호스트 작업에도 적용. `auto-approve-tools`에 CLI 도구 이름(`shell_exec` 등)도 허용 | 서버 소유자의 전역 정책이 PC 작업에도 그대로 적용 |
| 도구 구성 | 호스트가 선언한 로컬 도구 + 서버의 `ssh_exec`·worker. **서버 파일 도구는 넣지 않음** (호스트가 선언하지 않은 것도) | 읽기 전용 호스트에서 쓰기만 서버 작업 공간으로 가는 혼동을 막음 |
| 읽기 전용 | `pa host --read-only`: `file_list`·`file_read`·`file_search`만 선언 | 코드 조사·분석만 맡길 때 |
| 동시 작업 | 호스트당 1개. 대기·실행 중인 작업이 있으면 `run_task`가 `BUSY` | 같은 폴더를 두 작업이 동시에 고치지 않게 |
| 연결이 끊기면 | 작업은 계속하고, 도구 호출마다 그때 연결된 같은 이름의 호스트를 찾음. 없으면 `CLIENT_DISCONNECTED` 도구 오류 | 잠깐 끊겼다 재연결되면 이어서 진행. 계속 없으면 모델이 결과를 보고 |
| 진행 표시 | 호스트에 `host.task`(시작·끝), `agent.status`, `tool.activity`(서버 도구) | PC 앞의 사람이 보고 멈출 수 있게 |
| 대화 기록 | 호스트 작업의 대화는 `client_type=mcp`에 호스트의 작업 폴더 이름·키를 저장 | 목록에서 어느 폴더에서 한 작업인지 보임 |

---

## 3. 프로토콜 (WebSocket, protocol 2에 추가)

### 3.1 클라이언트 → 서버: `host.register`

```json
{"type":"host.register","protocol":2,"version":"0.4.0","name":"macbookpro-CodeAgent-Emma",
 "tools":["file_list","file_read","file_search","file_write","file_edit","shell_exec"],
 "workspace":{"name":"CodeAgent-Emma","os":"darwin","shell":"zsh","key":"0123456789abcdef"},
 "approval":"caller"}
```

| 필드 | 규칙 |
|---|---|
| `protocol` | 2 |
| `name` | 1~40자, 문자·숫자·`.`·`_`·`-` |
| `tools` | 서버 카탈로그에 있는 것만 채택 (`session.start`와 같음). 하나도 없으면 `INVALID_MESSAGE` |
| `workspace.key` | 필수. 16~64자리 16진수 (`session.start`와 같은 규칙) |
| `approval` | `caller`(기본) 또는 `local` |
| `features` | 선택. 지원하는 선택 기능. 지금은 `tool.check`(3.5)만 있고, 모르는 이름은 무시 |

- 연결 하나에 `session.start`와 `host.register` 중 하나만 할 수 있습니다. 이미 했으면 `SESSION_ALREADY_STARTED`.
- 같은 이름이 연결되어 있으면: 작업 폴더 키가 같으면 새 연결로 바꾸고 이전 연결에 `error`(`CLIENT_REPLACED`)를 보낸 뒤 닫습니다. 키가 다르면 새 연결에 `error`(`CLIENT_NAME_TAKEN`).

### 3.2 서버 → 클라이언트

| type | 필드 | 설명 |
|---|---|---|
| `host.registered` | `name`, `tools`(채택된 도구), `approval`, `limits`{`max_output_chars`, `approval_timeout_sec`} | 등록 완료 |
| `host.task` | `event`(`started`·`finished`), `task_id`, `chat_id`, `instruction`(앞 200자, started만), `status`·`error_code`(finished만) | 이 호스트에서 실행하는 MCP 작업의 시작·끝 |
| `tool.execute` | 기존 필드 + `pre_approved`(위험 도구를 서버가 이미 승인받았을 때만 `true`) | 로컬 도구 실행 |
| `tool.check` | `check_id`, `tool_name`, `arguments` | 위험 도구를 실행하지 않고 미리 확인 (3.5, `features`에 `tool.check`를 선언한 호스트만) |
| `tool.cancel`, `tool.activity`, `agent.status` | 기존과 같음 | 작업 취소·서버 도구 표시·진행 상태 |
| `error` | `CLIENT_REPLACED`, `CLIENT_NAME_TAKEN` 등 | |

`tool.result`는 기존과 같습니다(호스트 연결에서도 받음). `tool.check`에는 `tool.check_result`(`check_id` + `result` 또는 `error`{`code`, `message`})로 답합니다.

### 3.3 `pre_approved` 처리 규칙

| 받는 쪽 | 위험 도구 처리 |
|---|---|
| 호스트 `caller` | `pre_approved: true`일 때만 실행(변경 내용·명령을 화면에 보여 줌). 없으면 `REJECTED`("요청자 승인 없이 온 위험 작업이라 실행하지 않았습니다(변경 없음)") |
| 호스트 `local` | `pre_approved`를 무시하고 터미널에서 묻는다 (대화형 `pa`와 같은 승인 화면) |
| 대화형 `pa` | 지금처럼 항상 직접 묻는다 (`pre_approved` 무시) |

### 3.4 오류 코드

| 구분 | 코드 | 상황 |
|---|---|---|
| ErrorCode | `CLIENT_NOT_CONNECTED` | `run_task`의 `client`가 연결되어 있지 않음, 또는 작업을 시작할 때 연결이 없음 |
| ErrorCode | `CLIENT_NAME_TAKEN` | 다른 폴더의 호스트가 같은 이름으로 연결되어 있음 |
| ErrorCode | `CLIENT_REPLACED` | 같은 폴더의 새 연결로 바뀌어 이 연결을 닫음 |
| 도구 오류 | `CLIENT_DISCONNECTED` (기존) | 실행 대기 중 호스트 연결이 끊김, 또는 도구를 호출할 때 호스트가 없음 |

### 3.5 승인 전 미리 확인 (`tool.check`)

`caller` 호스트에서 위험 도구(`file_edit`·`file_write`·`shell_exec`)를 요청자에게 승인받기 전에, 서버가 호스트에 `tool.check`를 보내 **실행하지 않고** 확인합니다. 호스트가 `features`에 `tool.check`를 선언하지 않았으면(이전 버전 `pa`) 보내지 않고 예전처럼 인자만으로 승인을 요청합니다.

| 도구 | 호스트가 하는 일 | `result` |
|---|---|---|
| `file_edit` | 실행과 같은 판단(`planEdit`)으로 `old_str` 1회 일치 확인 | `diff`(통합 diff, 문맥 3줄), `warnings`(앞뒤 줄 중복, 지워지는 줄, 들여쓰기만 바뀐 줄, 자리표시자) |
| `file_write` | 실행과 같은 판단(`planWrite`) | `diff`(새 파일은 `--- /dev/null`, `append`는 추가된 줄), `warnings`(통째 덮어쓰기, 줄바꿈 없는 파일에 이어 쓰기, 자리표시자) |
| `shell_exec` | PowerShell: `Parser.ParseInput` 구문 검사, `Get-Command`로 없는 명령, AST 허용 목록으로 읽기 전용 판정. bash·zsh·sh: `-n` 구문 검사, `command -v`, 허용 목록 판정. cmd: 판정하지 않음 | `warnings`, `read_only` |

- 실행해도 실패할 작업(`EDIT_MATCH_ERROR`, `FILE_NOT_FOUND`, `SYNTAX_ERROR`, `INVALID_ARGUMENTS` 등)은 `error`로 답하고, 서버는 승인을 묻지 않고 그 오류를 모델에 돌려줍니다(메시지에 "승인 요청 전에 PC에서 확인해 걸렸고, 실행하지 않았습니다"를 붙임).
- 서버는 20초 안에 답이 없으면 미리보기 없이(경고만 붙여) 승인을 요청합니다. 연결이 끊겼으면 `CLIENT_DISCONNECTED`.
- 서버는 `diff`가 있으면 승인 요청의 `arguments`에서 `old_str`·`new_str`·`content`를 빼고 `diff`를 보여 줍니다. `read_only`는 요청자가 `approve_read_only`를 끄지 않았을 때 자동 승인에 씁니다.
- 확인과 실행 사이에 파일이 바뀌면, 실행할 때 다시 하는 같은 판단에서 걸립니다(실행 결과의 `EDIT_MATCH_ERROR`).

---

## 4. 서버 설계

### 4.1 구성

```mermaid
flowchart LR
    Caller["Claude Code<br/>(MCP 클라이언트)"] -->|"run_task(client)"| Mcp["McpTaskService"]
    Mcp --> Loop["AgentLoop"]
    Loop --> Disp["ToolDispatcher"]
    Disp -->|"서버 도구 (ssh_exec)"| Server["서버에서 실행"]
    Disp -->|"로컬 도구"| Hosts["HostRegistry<br/>이름 → 연결"]
    Hosts -->|"tool.execute"| Host["pa host<br/>(사용자 PC)"]
    Host -->|"tool.result"| Disp
    Disp -.->|"위험 도구 (caller)"| Approve["McpApprovalGateway<br/>→ respond_approval"]
```

| 패키지 | 클래스 | 역할 |
|---|---|---|
| `host` | `HostRegistry`, `HostInfo` | 연결된 호스트 목록, 이름 규칙, 작업 예약 (신규) |
| `ws` | `AgentWebSocketHandler` | `host.register` 처리, 연결 종료 시 해제, `tool.result`를 연결 기준으로 처리 |
| `ws.protocol` | `HostRegisteredMessage`, `HostTaskMessage`, `ToolExecuteMessage`(+`pre_approved`) | 메시지 |
| `orchestrator` | `ClientInfo`(+`host`), `SessionToolsResolver`, `ToolDispatcher`, `OrchestratorService` | 호스트 작업의 도구 구성·실행 위치·승인·상태 전달 |
| `tool.client` | `ClientToolGateway` | 실행 대상 연결과 `pre_approved` 전달 |
| `mcp` | `McpTools`, `McpTaskService`, `McpTask`, `McpApprovalGateway` | `list_clients`, `client` 인자, 예약, 정책 |

### 4.2 `HostRegistry`

```java
public record HostInfo(String name, String sessionId, String version, List<String> tools,
                       String workspaceName, String os, String shell, String workspaceKey,
                       Approval approval, OffsetDateTime connectedAt) {
    public enum Approval { CALLER, LOCAL }
}
```

| 메서드 | 동작 |
|---|---|
| `register(HostInfo)` | 같은 이름이 없으면 등록. 같은 이름·같은 키면 교체하고 이전 정보를 돌려줌. 같은 이름·다른 키면 `AgentException(CLIENT_NAME_TAKEN)` |
| `unregister(sessionId)` | 그 연결이 등록된 호스트면 제거 (교체된 뒤의 이전 연결이면 아무것도 하지 않음) |
| `find(name)`, `list()` | 조회 |
| `tryReserve(name, taskId)` | 호스트당 작업 1개. 이미 다른 작업이 있으면 false |
| `release(name, taskId)` | 예약한 작업이 맞을 때만 해제 |
| `reservedTask(name)` | 예약한 작업 id |

- 메모리에만 둡니다(서버 1대). 서버가 재시작되면 `pa host`가 재연결하면서 다시 등록합니다.
- 예약은 이름 기준이라 재연결해도 유지됩니다.

### 4.3 WebSocket 처리 (`AgentWebSocketHandler`)

- `host.register`: 3.1 검증 → 세션 id 발급 → `WsSessionRegistry.register(sessionId, ws)` → `HostRegistry.register` → 교체된 이전 연결이 있으면 `CLIENT_REPLACED`를 보내고 닫음 → `host.registered`.
- `session.start`: 이 연결이 이미 호스트로 등록되어 있으면 `SESSION_ALREADY_STARTED`.
- `tool.result`: 지금은 `requireContext(ws).sessionId()`로 찾습니다 → 대화 세션이 없는 호스트 연결도 받도록 `WsSessionRegistry.sessionIdOf(ws)`로 찾습니다. 없으면 `SESSION_NOT_STARTED`.
- 연결 종료: 기존 처리(대기 중 도구를 `CLIENT_DISCONNECTED`로 끝냄)에 `HostRegistry.unregister(sessionId)`를 더합니다. 진행 중인 MCP 작업은 취소하지 않습니다(2장).

### 4.4 MCP 작업 (`McpTaskService`, `McpTools`)

`run_task(instruction, chat_id, client, wait_seconds)`:

1. `client`가 있으면 연결되어 있는지 확인합니다. 없으면 `CLIENT_NOT_CONNECTED`("연결된 클라이언트가 아닙니다: x. list_clients로 확인하세요 (연결됨: a, b)").
2. 작업 id를 만들고 `tryReserve(client, taskId)`. 실패하면 `BUSY`("클라이언트 x는 다른 작업(task_id …)을 처리 중입니다").
3. 새 대화면 `chatService.create(userId, "mcp", 호스트 폴더 이름, 호스트 작업 폴더 키)`. 대화 잠금 실패 등 이후 단계가 실패하면 예약을 풉니다.
4. 실행 시작 때 호스트를 다시 찾습니다. 없으면 작업을 `failed`/`CLIENT_NOT_CONNECTED`로 끝냅니다. 있으면 `ClientInfo.mcpOnHost(...)`(유형 `mcp`, `host`=이름, 도구·폴더·OS·셸은 호스트 정보)로 세션을 만들고 호스트에 `host.task`(`started`)를 보냅니다.
5. 끝나면(완료·실패·취소 모두) 예약을 풀고 `host.task`(`finished`)를 보냅니다. 대기 중 취소(`cancel_task`)도 예약을 풉니다.

- `McpTask`에 `client`를 저장하고 `get_task`에 `client`로 보여 줍니다.
- `list_clients` 결과:

```json
{"clients":[{"name":"macbookpro-CodeAgent-Emma","workspace":"CodeAgent-Emma","os":"darwin","shell":"zsh",
  "tools":["file_list","file_read","file_search","file_write","file_edit","shell_exec"],
  "approval":"caller","version":"0.4.0","connected_at":"2026-10-15T10:00:00+09:00","busy":false}]}
```

  `busy`가 true면 `task_id`도 넣습니다.

### 4.5 도구 구성과 실행 위치

`ClientInfo`에 `host`(호스트 이름, 호스트 작업이 아니면 null)를 추가하고 `targetsHost()` = `isMcp() && host != null`.

`SessionToolsResolver.resolve`:

| 세션 | 로컬 도구 (CLIENT) | 서버 도구 (SERVER) |
|---|---|---|
| 웹, MCP(호스트 없음) | 없음 | 전부 (지금과 같음) |
| 대화형 CLI | 선언·채택된 것 | 나머지 전부 (지금과 같음) |
| MCP + 호스트 | 호스트가 선언·채택한 것 | 로컬 도구 카탈로그에 이름이 있는 서버 도구(파일 도구)는 **제외**, 나머지(`ssh_exec`)만 |

worker는 지금처럼 같은 도구 구성을 씁니다(`worker_file`은 PC에서 실행).

`ToolDispatcher`의 CLIENT 경로:

```text
대상 연결 = 호스트 작업이면 HostRegistry.find(host).sessionId (없으면 CLIENT_DISCONNECTED 도구 오류)
            아니면 지금처럼 세션 id
위험 도구이고 호스트 작업이면
    호스트 approval = caller → McpApprovalGateway.requestAndWait (거절이면 rejectedWithReason), 승인이면 pre_approved
    호스트 approval = local  → 서버 정책만 확인(deny면 거절, auto-approve 목록은 통과), 승인은 호스트가 받음
ClientToolGateway.execute(대상 연결, spec, call, preApproved)
```

- `ClientToolGateway`: `pre_approved`면 제한 시간에 로컬 승인 대기 시간을 더하지 않습니다(위험하지 않은 도구와 같음).
- 서버 도구(`ssh_exec`)를 쓸 때는 대화형 CLI처럼 호스트에도 `tool.activity`를 보냅니다.
- `McpApprovalGateway`의 `auto-approve-tools` 검증은 서버 위험 도구 또는 **로컬 위험 도구**(`file_write`, `file_edit`, `shell_exec`)면 통과합니다. `file_write`·`file_edit`는 서버와 로컬에 같은 이름이 있어 둘 다에 적용됩니다.

### 4.6 상태 전달

- 상태(`agent.status`)를 보내는 곳(메인 콜백의 `onStatus`·진행, `ToolDispatcher`의 상태)에서, 호스트 작업이면 호스트 연결로 보냅니다. 연결은 보낼 때마다 이름으로 찾습니다(재연결해도 이어짐).
- 답변 조각(`chat.delta`)은 보내지 않습니다(호스트는 결과를 보여 주는 화면이 아님).

### 4.7 시스템 프롬프트 (`prompts/main-mcp-host.md`)

MCP 프롬프트(요청자는 AI 에이전트, 보고 형식, REJECTED 규칙)와 CLI 프롬프트(프로젝트 루트 기준 경로, 읽고 나서 수정, 셸 문법)를 합칩니다. `{host}`, `{workspace_name}`, `{os}`, `{shell}`을 채웁니다. 추가 규칙:

- 요청자도 같은 폴더에서 작업할 수 있으므로, 지시받은 범위 밖의 파일은 바꾸지 않습니다.
- `CLIENT_DISCONNECTED`는 PC 연결이 끊긴 것입니다. 같은 작업을 반복하지 말고 그때까지의 결과를 보고합니다.

설정: `agent.prompts.mcp-host` (기본 `classpath:prompts/main-mcp-host.md`).

### 4.8 MCP 안내 문구

- 서버 `instructions`에 추가: "사용자 PC의 프로젝트에서 작업하게 하려면 list_clients로 연결된 PC를 확인하고 run_task의 client에 이름을 넣으세요. 같은 폴더를 동시에 고치지 않도록, 맡긴 작업이 끝난 뒤 그 파일을 수정하세요."
- `run_task`의 `client` 설명: "작업할 사용자 PC(list_clients의 name). 생략하면 서버 작업 공간에서 실행합니다."

---

## 5. CLI 설계: `pa host`

```text
pa host [--name <이름>] [--approve caller|local] [--read-only] [--root <dir>] [--server <url>] [--shell <path>]
```

| 옵션 | 기본값 | 설명 |
|---|---|---|
| `--name` | `<컴퓨터 이름>-<폴더 이름>` (허용 문자 외는 `-`, 40자까지) | 작업을 맡기는 쪽이 지정할 이름 |
| `--approve` | `caller` | `caller`: 작업을 맡긴 에이전트가 승인한 위험 작업만 실행. `local`: 이 터미널에서 직접 승인(대화형 터미널 필요) |
| `--read-only` | 꺼짐 | `file_list`, `file_read`, `file_search`만 제공 |

동작:

1. 연결 → `host.register` → 화면에 이름·폴더·승인 방식·도구를 보여 주고 대기합니다.

   ```text
   엠마 작업 호스트 · macbookpro-CodeAgent-Emma · /Users/jhk26/CodeAgent-Emma
   승인: 작업을 맡긴 에이전트가 승인한 위험 작업만 실행
   도구: file_list, file_read, file_search, file_write, file_edit, shell_exec
   다른 에이전트가 run_task의 client에 "macbookpro-CodeAgent-Emma"를 넣으면 이 폴더에서 작업합니다. 종료: Ctrl+C
   ```

2. `host.task` started → `▶ 작업 시작 (chat 12): <지시 앞부분>`, finished → `■ 작업 끝: completed`.
3. `tool.execute` → 대화형 `pa`와 같은 도구 줄·결과 줄. 위험 도구는 3.3 규칙. `caller`에서도 변경 내용·명령 미리보기는 보여 주고 `(요청자 승인됨)`을 붙입니다.
4. `agent.status` → 스피너와 상태 줄, `tool.activity` → 서버 도구 줄.
5. 연결이 끊기면 5초마다 계속 재연결하고 다시 `host.register` 합니다. `CLIENT_REPLACED`를 받으면 재연결하지 않고 끝냅니다(같은 폴더에서 다른 `pa host`가 시작됨). `CLIENT_NAME_TAKEN`이면 `--name`을 바꾸라고 알리고 끝냅니다.
6. 이전 버전 서버가 `host.register`를 모르면("알 수 없는 type입니다") "서버가 작업 호스트를 지원하지 않는 이전 버전입니다. 서버를 최신 버전으로 배포하세요".

구현: `Session`에 `register({name, approval, tools})`와 호스트 모드를 추가하고(재연결 시 `start` 대신 `register`), `#execute`의 위험 도구 처리에 3.3 규칙을 넣습니다. UI에는 호스트 배너와 작업 줄을 추가합니다.

---

## 6. 보안

| 위험 | 대응 |
|---|---|
| MCP 토큰을 가진 에이전트가 엠마를 거쳐 PC에서 명령 실행 | `pa host`를 실행한 PC·폴더에서만. 기본 `caller`라 위험 작업은 매번 요청자 승인 필요. `local`·`--read-only` 선택 가능. 모든 도구 실행이 호스트 화면에 보이고 Ctrl+C로 즉시 끊김 |
| 호스트가 서버의 승인을 믿고 실행(`caller`) | `pa host`를 켤 때 사용자가 고른 방식이고 화면에 표시. 대화형 `pa`는 지금처럼 서버를 믿지 않음 |
| `auto-approve-tools`에 `shell_exec`를 넣으면 요청자 승인도 없이 PC에서 명령 실행 | 가이드에 경고. 기본값은 비어 있음 |
| 프로젝트 폴더 밖 접근 | 파일 도구는 기존 루트 제한(realpath). 셸은 기존처럼 제한 없음(승인 화면에 명령 전문) |
| 다른 PC·폴더의 호스트 밀어내기 | 같은 이름·다른 폴더는 거절 |
| 엠마의 실수로 PC의 실제 파일이 망가짐 | 승인 화면에 변경 내용. git으로 관리하는 폴더에서 쓰도록 가이드에 안내. `--read-only`로 조사만 맡길 수 있음 |

---

## 7. 설정·배포 변경

- `application.yml`: `agent.prompts.mcp-host: classpath:prompts/main-mcp-host.md`. 그 밖의 새 설정은 없습니다.
- 서버와 CLI를 모두 갱신해야 합니다: 서버는 `production` 배포, CLI는 각 PC에서 `git pull`(4.8 업데이트 절차).
- 사용 가이드 8장에 "PC에서 작업하게 하기 (`pa host`)"를 추가합니다.

---

## 8. 구현 순서와 완료 기준

| Phase | 구현 내용 | 완료 기준 |
|---|---|---|
| H1. 호스트 등록 | `HostRegistry`, `host.register`/`host.registered`, 교체·거절, 연결 종료 해제, `tool.result` 연결 기준 처리 | T1~T3 통과 |
| H2. MCP 작업 연결 | `ClientInfo.host`, 도구 구성, 실행 위치, 승인(`caller`·`local`·정책), `pre_approved`, `list_clients`, `run_task.client`, 예약, `get_task.client`, `host.task`, 상태 전달, 프롬프트, 안내 문구 | T4~T12 통과, 기존 테스트 전부 통과 |
| H3. CLI `pa host` | 옵션, 등록, 승인 규칙, 화면, 재연결·교체·이전 서버 | P1~P7 통과 (세 OS CI) |
| H4. 문서 | 사용 가이드, README, 노트 | — |
| H5. 운영 확인 | 서버 배포 + PC에서 `git pull` → Claude Code에서 `list_clients` → `run_task(client)` | A1~A4 |

---

## 9. 테스트

### 9.1 서버 (Testcontainers + FakeModelStrategy, `TestWsClient`로 호스트, `McpTestClient`로 요청자)

| ID | 시나리오 | 기대 결과 |
|---|---|---|
| T1 | `host.register` | `host.registered`(채택된 도구, `approval` 기본 `caller`, limits). 잘못된 이름·승인 방식·키 → `INVALID_MESSAGE`. 같은 연결에서 다시 등록하거나 `session.start` → `SESSION_ALREADY_STARTED` |
| T2 | 같은 이름 | 같은 키면 이전 연결이 `CLIENT_REPLACED`를 받고 닫힘. 다른 키면 새 연결이 `CLIENT_NAME_TAKEN` |
| T3 | `list_clients` | 연결된 호스트 정보. 연결을 끊으면 사라짐 |
| T4 | `run_task(client)`에서 읽기 도구 | 호스트가 `tool.execute`(`pre_approved` 없음)를 받고, 결과가 모델에 전달됨. 대화의 작업 폴더가 호스트 것. `get_task.client`. 호스트가 `host.task` started·finished와 `agent.status`를 받음 |
| T5 | `caller` 호스트에서 위험 도구 | 작업이 `waiting_approval` → `respond_approval(true)` → 호스트가 `pre_approved: true`로 받음. 거절이면 호스트에 아무것도 가지 않고 REJECTED |
| T6 | `local` 호스트에서 위험 도구 | `waiting_approval` 없이 호스트가 `dangerous: true`, `pre_approved` 없이 받음 |
| T7 | 없는 `client` | `CLIENT_NOT_CONNECTED` (isError, 연결된 이름 안내) |
| T8 | 같은 호스트에 작업 2개 | 두 번째는 `BUSY`. 첫 작업이 끝나면 다시 가능 |
| T9 | 실행 중 호스트 연결 끊김 | 대기 중이던 도구는 `CLIENT_DISCONNECTED`. 같은 이름으로 재연결하면 다음 도구 호출은 새 연결로 감 |
| T10 | 읽기 전용 호스트 | 모델에 넘어간 도구에 `file_read`는 있고 `file_write`(로컬·서버 모두)는 없음. `ssh_exec`, worker는 있음 |
| T11 | 호스트 작업의 시스템 프롬프트 | 호스트 프롬프트에 이름·폴더·OS·셸이 채워짐 |
| T12 | 작업 시작 전 호스트가 사라짐 | 작업이 `failed`/`CLIENT_NOT_CONNECTED`, 예약 해제 |

단위 테스트: `HostRegistry`(교체·거절·예약), `SessionToolsResolver`(4.5 표), `McpApprovalGateway`(로컬 위험 도구의 auto-approve 검증, `local`용 정책 확인).

### 9.2 CLI (`node --test`, 가짜 WebSocket)

| ID | 대상 | 검증 내용 |
|---|---|---|
| P1 | 등록 | `host.register`에 이름·도구·작업 폴더·승인 방식. `--read-only`면 읽기 도구만 |
| P2 | `caller` | `pre_approved` 있는 위험 도구는 묻지 않고 실행, 없으면 REJECTED, 위험하지 않은 도구는 실행 |
| P3 | `local` | 위험 도구를 터미널에서 묻고 답대로 처리 |
| P4 | 화면 | `host.task` 시작·끝 줄, 상태 |
| P5 | 재연결 | 끊기면 다시 `host.register` (`session.start` 아님) |
| P6 | 교체·이름 충돌·이전 서버 | `CLIENT_REPLACED`면 재연결하지 않고 끝남, `CLIENT_NAME_TAKEN`·이전 서버는 알기 쉬운 오류 |
| P7 | 기본 이름 | 허용 문자 외는 `-`, 40자 제한 |

### 9.3 운영 확인 (H5)

| ID | 시나리오 | 기대 결과 |
|---|---|---|
| A1 | Mac에서 `pa host` → Claude Code에서 `list_clients` → `run_task(client)` "README 요약" | 엠마가 Mac의 파일을 읽고 요약 |
| A2 | 파일 수정 작업 | Claude가 `respond_approval`로 승인 → Mac의 파일이 바뀌고 호스트 화면에 변경 내용 |
| A3 | 작업 중 호스트에서 Ctrl+C | 도구 오류(`CLIENT_DISCONNECTED`) 뒤 엠마가 보고, `get_task`에서 확인 |
| A4 | Windows PC에서 `pa host` | PowerShell 명령으로 동작 |

---

## 10. 위험과 대응

| 위험 | 대응 |
|---|---|
| Claude Code와 엠마가 같은 파일을 동시에 고침 | 프롬프트(범위 밖 파일 금지)와 MCP 안내(끝난 뒤 수정). 호스트당 작업 1개 |
| 노트북이 잠들어 연결이 끊김 | 재연결이 계속 시도됨. 그동안의 작업은 도구 오류로 보고됨 |
| 로컬 모델의 실수 | 기본 `caller`에서 요청자가 변경 내용·명령을 보고 승인. git 관리 폴더 권장 |
| 대화형 `pa`의 승인 원칙과 헷갈림 | 대화형 `pa`는 바뀌지 않음(`pre_approved` 무시). `pa host` 시작 화면에 승인 방식 표시 |

---

## 11. 결정이 필요한 사항 (지시가 없으면 기본값으로 진행)

| 항목 | 기본값 | 대안 |
|---|---|---|
| 위험 작업 승인 | `caller` (작업을 맡긴 에이전트가 승인) | `local` (PC 앞의 사람이 승인) — `pa host --approve local`로 선택 가능 |
| 호스트 이름 | `<컴퓨터 이름>-<폴더 이름>` | 항상 `--name` 필수 |
| 호스트당 동시 작업 | 1개 | 여러 개 |
| 호스트 작업의 서버 파일 도구 | 제외 | 같이 제공 (서버 작업 공간) |
| 대화형 `pa`에서 작업 받기 | 하지 않음 | `/host` 명령으로 켜기 |
