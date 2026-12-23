# 대화 목록·이어가기와 MCP 서버 상세 설계서 (구현용)

> 기존 상세 설계서(`personal-agent-detailed-design.md`)와 CLI 설계서(`cli-local-agent-design.md`)를 확장합니다. 여기 정의되지 않은 내용은 기존 설계서를 따릅니다.
> 기존 설계서 0장(구현 에이전트 지침)을 그대로 적용하고, 결정 사항은 `docs/architecture/IMPLEMENTATION_NOTES.md`에 기록합니다.
>
> **구현 상태 (2026-10-16)**: 기능 A(대화 목록·이어가기, D1~D3) 구현 완료. 기능 B(MCP 서버) M1~M4 완료: 운영에서 실제 Claude Code의 작업 위임을 확인했습니다(2026-10-14, MCP 대화 기록). 설계와 다르게 한 부분은 `IMPLEMENTATION_NOTES.md`의 "MCP 서버".
>
> **이후 추가**: 작업 중 진행 상황 `progress`와 오류 코드 `MODEL_TIMEOUT`·`MODEL_OUTPUT_LIMIT`(model-streaming-design.md), 작업할 PC 지정 `run_task.client`·`list_clients`·`get_task.client`(mcp-host-design.md). 아래 4.3에 요약을 더했습니다.
>
> **이후 추가 (2026-10-17~31)**: 운영 피드백에 따른 승인 요청의 diff·`warnings`, 미리 승인(`approve_commands`·`approve_paths`·`approve_read_only`), 거절하며 다시 하게 하기(`retry`), 응답 줄이기(`since`), 반복 한도(`max_steps`), 정해진 명령 실행(`commands`, `stop_when`, 오류 코드 `COMMAND_FAILED`)과 `tool_calls`의 `exit_code`·출력 끝부분은 `IMPLEMENTATION_NOTES.md`의 "엠마 피드백 반영"·"엠마 피드백 2차 반영"과 사용 가이드 8.4.
>
> **이후 추가 (2026-11-18)**:
> - 승인: `pending_approval.warnings`에 위험 경고, 금지 명령은 승인 요청 없이 `BLOCKED`, 승인을 기다린 시간은 작업 제한 시간에서 뺌: [approval-safety-design.md](approval-safety-design.md).
> - `tool_calls[].output_file`(잘린 셸 출력을 저장한 파일): [tool-results-design.md](tool-results-design.md).
> - `run_task`의 `skill`, `list_chats`의 `query`(메시지 검색), `list_clients`의 `skills`, 엠마의 `memory`·`chat_search`·`chat_read`·`skill_view` 도구: [memory-skills-design.md](memory-skills-design.md). 대화 목록 `chat.list`에도 `query`가 있습니다.
> - 서버 재시작 뒤 대기 작업 이어 실행, `run_task`의 `idempotency_key`와 `tools`(도구 집합): [loop-control-design.md](loop-control-design.md) 3·5장.
> - `run_task`의 `server`(원격 서버에서 `commands`), 예약 작업 `schedule_task`·`list_schedules`·`delete_schedule`: [background-schedule-design.md](background-schedule-design.md) 3장.

## 1. 개요

### 1.1 목표

| 기능 | 내용 |
|---|---|
| A. 대화 목록·이어가기 | 저장된 대화 목록을 조회하고, 골라서 이어갑니다. 이어갈 때 직전 대화 내용을 보여줍니다. CLI(`pa chats`, `pa -c`, `pa --resume`)와 웹 모두 지원 |
| B. MCP 서버 | Claude Code·Codex·Cursor 같은 다른 AI 에이전트가 MCP 클라이언트로 접속해 이 에이전트(엠마)에게 작업을 맡기고 결과를 받습니다. 엠마의 위험한 작업은 **실행 전에 호출한 에이전트가 승인·거절**하고, 실제로 실행된 도구와 결과를 검증할 수 있습니다(감독) |

### 1.2 범위

- 서버: 대화 목록·이력 조회 프로토콜, 대화 제목, 작업 디렉터리 식별 키, 대화 단위 동시 실행 제한
- CLI: 목록 조회, 최근 대화 이어가기, 대화 선택, 이전 대화 표시
- 웹: 최근 대화 목록과 이어가기, 이전 대화 표시
- MCP: Streamable HTTP(Stateless) 서버, 토큰 인증, 작업 위임·감독 도구 6종(이후 `list_clients`를 더해 7종), 비동기 작업 관리, 승인 위임, 감독용 상세 이력

### 1.3 범위 외

- 대화 삭제·이름 변경·검색
- MCP OAuth 인증(정적 Bearer 토큰만), tailnet 밖 공개(Tailscale Funnel 등)
- 이 에이전트가 다른 MCP 서버의 도구를 쓰는 기능(MCP 클라이언트)
- MCP resources·prompts·sampling·elicitation, 진행 상황 알림 (승인은 elicitation 대신 도구 호출로 처리: 클라이언트 지원 편차가 없고 Stateless에서도 동작). 진행 상황은 이후 `get_task`의 `progress` 필드로 추가(알림이 아니라 조회)
- 긴 대화 요약(압축). 컨텍스트 맞추기는 구현 완료(9장 참고)

---

## 2. 주요 결정

| 항목 | 결정 | 이유 |
|---|---|---|
| 목록 단위 | MySQL `chat` 테이블 | Redis `chat_session`은 연결 단위라 목록에 맞지 않음 |
| 대화 제목 | 첫 사용자 메시지 앞 100자를 `chat.title`에 저장 (V3, 기존 대화 백필) | 목록 조회 때마다 메시지를 읽지 않음 |
| 빈 대화 | 목록에서 제외 (`title IS NULL`) | 세션만 열고 메시지 없이 끝난 대화가 목록을 채우지 않게 |
| 작업 디렉터리 식별 | CLI가 `workspace.key` = SHA-256(호스트명 + 실제 경로) 앞 16자를 보냄 | 같은 이름 폴더를 구분하면서 경로는 서버에 보내지 않음 |
| 정렬·페이지 | 최근 활동(`dt_up`) 내림차순, `limit`/`offset` | 단일 사용자라 데이터가 적음. 가장 단순한 방식 |
| 동시 실행 | 같은 대화는 한 번에 한 요청만 (웹·CLI·MCP 공통) | 이력이 섞이는 것 방지 |
| MCP 역할 | **서버** (다른 에이전트가 클라이언트) | "다른 AI 에이전트의 명령을 받는" 방향 |
| MCP 전송 | Streamable HTTP **Stateless**, 엔드포인트 `/mcp` | 배포·재시작 때 MCP 세션이 끊기지 않음. 서버 → 클라이언트 알림이 필요 없음 |
| MCP 인증 | 별도 토큰 `MCP_ACCESS_TOKEN`, `Authorization: Bearer` | 웹 토큰과 분리해 따로 교체·폐기 |
| 오래 걸리는 작업 | `run_task`가 최대 `wait_seconds`(기본 50초) 기다렸다가, 끝나지 않으면 `task_id`를 돌려주고 `get_task`로 이어서 확인 | MCP 클라이언트의 도구 호출 제한 시간(예: 60초)에 걸리지 않음 |
| MCP 작업의 위험 도구 | **호출한 에이전트에게 승인 위임**(기본): 작업이 `waiting_approval`로 멈추고, 호출자가 인자를 보고 `respond_approval`로 승인·거절. 설정으로 전부 거절(`deny`)·일부 자동 허용도 가능 | 다른 에이전트(예: Claude Code)가 엠마를 감독. 엠마가 무엇을 하려는지 **실행 전에** 확인 |
| 감독용 이력 | `get_chat_history`의 `include_tools` 옵션으로 도구 인자·결과까지 반환 | 최종 보고만으로는 실제로 한 일을 검증할 수 없음 (실측: 거절된 수정을 했다고 보고, 9장) |
| MCP 작업 도구 위치 | 서버 (웹 세션과 같음: 서버 작업 공간, ssh_exec, worker) | CLI가 연결되어 있지 않음. 이후 `run_task`의 `client`로 `pa host`를 켠 PC의 폴더를 지정할 수 있게 됨(mcp-host-design.md) |
| MCP 작업 동시성 | 동시 1개 실행 + 대기열 10개, 초과 시 BUSY | GPU 1대에서 모델 호출이 겹치지 않게 |
| 작업 상태 | Redis `agent:mcp_task:{task_id}` (완료 후 24시간), 실행 중 Future는 메모리 | 재시작 후에도 결과 조회 가능. 사라진 작업은 조회 시 INTERRUPTED |

---

## 3. 기능 A: 대화 목록·이어가기

### 3.1 DB (`V3__chat_list.sql`)

```sql
ALTER TABLE chat
    ADD COLUMN title         VARCHAR(100) NULL,
    ADD COLUMN workspace_key VARCHAR(64)  NULL,
    ADD INDEX idx_chat_user_updated (user_id, dt_up);

-- 기존 대화 제목 백필: 첫 USER 메시지
UPDATE chat c
JOIN (SELECT m.mpid, m.json_text
      FROM chat_message m
      JOIN (SELECT mpid, MIN(seq) AS seq FROM chat_message WHERE role = 'USER' GROUP BY mpid) f
        ON f.mpid = m.mpid AND f.seq = m.seq) first_user ON first_user.mpid = c.pid
SET c.title = LEFT(JSON_UNQUOTE(JSON_EXTRACT(first_user.json_text, '$.text')), 100)
WHERE c.title IS NULL;
```

- 컬럼·인덱스 추가만 하므로 이전 버전으로 롤백해도 동작합니다(배포 가이드 7장).
- 백필 제목의 줄바꿈 정리는 앱이 표시할 때 합니다(3.2 규칙과 동일하게 처리).

### 3.2 제목 규칙

- `MessageService.append`에서 USER 메시지를 저장할 때 `chat.title`이 비어 있으면 설정합니다. 이후 메시지로는 바꾸지 않습니다.
- 공백 문자(줄바꿈·탭 포함)를 공백 하나로 합치고 앞뒤 공백을 제거한 뒤 100자로 자릅니다.

### 3.3 서버 서비스

```java
public record ChatSummary(Long chatId, String title, String clientType, String workspaceName,
                          OffsetDateTime createdAt, OffsetDateTime updatedAt,
                          long messageCount, boolean running) {}

public record ChatListQuery(String clientType, String workspaceKey, int limit, int offset) {}

public record ChatListResult(List<ChatSummary> items, boolean hasMore) {}

public record HistoryItem(Role role, String text, OffsetDateTime createdAt) {}
```

| 메서드 | 동작 |
|---|---|
| `ChatService.list(userId, query)` | `user_id` 일치, `title IS NOT NULL`, 필터(client_type, workspace_key) 적용, `dt_up DESC, pid DESC`. `limit + 1`개를 읽어 `hasMore` 판단. `messageCount`는 조회된 chat_id들에 대해 `GROUP BY mpid` 1회 |
| `ChatService.history(chatId, userId, limit)` | 사용자 소유 확인(CHAT_NOT_FOUND). USER와 텍스트가 있는 ASSISTANT만, 최근 `limit`개를 시간순으로 반환. TOOL과 텍스트 없는 ASSISTANT(도구 호출만)는 제외 |
| `ChatLocks` (신규, 메모리) | `tryLock(chatId)` / `unlock(chatId)` / `isLocked(chatId)`. 웹·CLI의 `chat.send`, MCP 작업이 같은 잠금을 사용. `ChatSummary.running`에 반영 |

- `limit`: 목록 1~100(기본 20), 이력 1~50(기본 10). 범위 밖이면 경계값으로 맞춥니다.
- 시각은 Asia/Seoul 오프셋의 ISO-8601 문자열로 내보냅니다.

### 3.4 WebSocket 프로토콜 (protocol 2에 추가, 하위 호환)

**클라이언트 → 서버**

| type | 필드 | 세션 필요 | 설명 |
|---|---|---|---|
| `chat.list` | `client_type`(선택: web/cli/mcp), `workspace_key`(선택), `limit`, `offset` | **아니오** | 대화 목록. `session.start` 전에 보낼 수 있음 |
| `chat.history` | `limit`(선택) | 예 | 현재 세션 대화의 최근 메시지 |

**서버 → 클라이언트**

```json
{"type":"chat.list.result","items":[
  {"chat_id":42,"title":"README 고쳐줘","client_type":"cli","workspace_name":"my-project",
   "created_at":"2026-10-12T15:02:11+09:00","updated_at":"2026-10-12T15:10:40+09:00",
   "message_count":14,"running":false}],
 "has_more":false}
{"type":"chat.history.result","chat_id":42,"messages":[
  {"role":"user","text":"README 고쳐줘","created_at":"…"},
  {"role":"assistant","text":"수정했습니다. …","created_at":"…"}]}
```

- `session.start.client.workspace`에 `key`(선택, `^[0-9a-f]{16,64}$`)를 추가합니다. 형식이 맞지 않으면 무시합니다. 새 대화를 만들 때 `chat.workspace_key`에 저장합니다.
- `chat.send` 시 해당 대화가 다른 연결이나 MCP 작업에서 처리 중이면 `BUSY`입니다(기존: 같은 세션만 검사).

### 3.5 CLI

| 명령 | 동작 |
|---|---|
| `pa chats` | 이 폴더(`workspace_key`)의 최근 대화 20개. 없으면 "이 폴더의 대화가 없습니다. `pa chats --all`로 전체 보기" |
| `pa chats --all` | 모든 대화 (웹·CLI·MCP) |
| `pa -c`, `pa --continue` | 이 폴더의 가장 최근 cli 대화를 이어감. 없으면 새 대화로 시작하고 안내 |
| `pa --resume` (번호 없음) | 최근 대화 목록을 보여주고 번호를 입력받음. Enter는 새 대화. TTY가 아니면 오류 |
| `pa --resume 42` | 기존과 동일 |
| `-p`와 함께 `-c` | 이 폴더의 최근 대화에 단발 요청 |
| REPL `/chats` | 목록 표시 (`/chats all`은 전체) |
| REPL `/resume` | 선택 화면, `/resume 42`는 바로 이어가기 |

목록 출력 예:

```text
  번호   마지막 활동   유형   제목
  42     3분 전        cli    README 고쳐줘
  37     어제 21:14    web    서버 디스크 점검
  31     10/09         mcp    로그 파일 요약해줘 (my-project)
```

- 이어가면 `chat.history`(최근 6개)를 받아 "이전 대화"로 보여줍니다. 메시지당 500자에서 자르고 `…`를 붙입니다. 서버 텍스트는 기존처럼 제어 문자를 제거해 출력합니다.
- `workspace.key` = `sha256(os.hostname() + '\0' + realpath(root))`의 16진수 앞 16자.
- 다른 유형(web·mcp)의 대화를 CLI에서 이어가면 이후 파일 도구는 내 PC에서 실행됩니다. 선택 화면에서 유형을 함께 보여줍니다.

### 3.6 웹 클라이언트

- 연결 직후 `chat.list`(최근 20개)를 보내 세션 영역에 목록을 표시합니다: 제목, 마지막 활동, 유형, 진행 중 표시.
- 항목 클릭 → `session.start`(해당 chat_id) → `session.started` 후 `chat.history`(최근 20개)를 받아 말풍선으로 표시하고 "이전 대화" 구분선을 넣습니다.
- **새 대화** 버튼 → `session.start`(chat_id 없음). 기존 chat_id 입력칸은 제거합니다.
- 다른 대화로 바꾸려면 **대화 목록** 버튼 → 재연결 후 목록 표시(연결 1개당 세션 1개).
- 모든 서버 텍스트는 기존처럼 `textContent`로만 렌더링합니다.

---

## 4. 기능 B: MCP 서버

### 4.1 구성

```mermaid
sequenceDiagram
    participant X as 다른 에이전트 (MCP 클라이언트)
    participant N as nginx :8088
    participant S as app /mcp (Stateless)
    participant T as McpTaskService
    participant O as Orchestrator
    X->>N: POST /mcp tools/call run_task (Bearer 토큰)
    N->>S: 프록시
    S->>T: 작업 생성 (QUEUED)
    T->>O: handle(instruction) — 별도 실행기
    S-->>X: wait_seconds 안에 끝나면 completed + result
    S-->>X: 아니면 running + task_id
    X->>S: tools/call get_task(task_id, wait_seconds)
    Note over O,T: 엠마가 위험 도구 사용 시도 → 작업 일시 정지
    S-->>X: waiting_approval + pending_approval(도구·인자)
    X->>S: tools/call respond_approval(approved / 거절 사유)
    T->>O: 승인되면 실행, 거절되면 REJECTED(사유) 전달
    X->>S: tools/call get_task
    S-->>X: completed + result + tool_calls + approvals
```

- 의존성: `org.springframework.ai:spring-ai-starter-mcp-server-webmvc` (BOM 2.0.1, MCP Java SDK 2.0.0)
- 도구는 `@McpTool` 어노테이션 빈으로 등록합니다(`spring.ai.mcp.server.annotation-scanner.enabled=true`, Stateless SYNC 지원).
- Spring AI의 `ToolCallback` 빈은 만들지 않습니다(자동으로 MCP 도구로 노출되는 것을 피하기 위함).

```yaml
spring:
  ai:
    mcp:
      server:
        name: personal-agent
        version: 0.1.0
        protocol: STATELESS
        type: SYNC
        instructions: "개인 서버의 AI 에이전트(엠마)에게 작업을 맡깁니다. run_task로 요청하고, status가 running이나 queued이면 get_task로 결과를 확인하세요. waiting_approval이면 pending_approval의 도구와 인자를 확인하고 respond_approval로 승인 또는 거절하세요. 최종 보고는 tool_calls·approvals와 대조해 검증하세요."
        capabilities:
          tool: true
          resource: false
          prompt: false
          completion: false
        streamable-http:
          mcp-endpoint: /mcp

agent:
  prompts:
    mcp: classpath:prompts/main-mcp.md
  mcp:
    token: ${MCP_ACCESS_TOKEN:}        # 비어 있으면 /mcp 전체 거부 (MCP 비활성)
    allowed-origins: []                # Origin 헤더가 있는 요청은 이 목록에 있을 때만 허용
    approval-mode: caller              # caller: 호출자에게 승인 위임 / deny: 위험 도구 전부 거절
    auto-approve-tools: []             # 승인 없이 실행할 위험 도구 (예: [file_write]). 두 모드 모두에 적용
    approval-timeout: 10m              # 승인 대기 최대 시간. 지나면 거절
    task-timeout: 30m                  # MCP 작업 전체 제한 시간 (승인 대기 포함, loop.request-timeout 대신 사용)
    max-concurrent-tasks: 1
    max-queued-tasks: 10
    default-wait: 50s
    max-wait: 55s
    task-ttl: 24h
```

- `AgentProperties`에 `Mcp` record와 `Prompts.mcp`를 추가하고 기존 규칙대로 검증합니다. `auto-approve-tools`의 이름은 등록된 서버 도구여야 하고 `dangerous()`가 true여야 합니다. `approval-timeout`은 `task-timeout`보다 작아야 합니다(시작 시 검증).

### 4.2 인증·nginx

**McpAuthFilter** (`OncePerRequestFilter`, `/mcp`에만 적용)

1. `agent.mcp.token`이 비어 있으면 401 (`MCP 비활성`). 시작 로그에 한 번 안내합니다.
2. `Origin` 헤더가 있고 `allowed-origins`에 없으면 403 (MCP 사양의 DNS rebinding 방지 요구사항).
3. `Authorization: Bearer <token>`을 상수 시간 비교(`MessageDigest.isEqual`). 불일치·누락이면 401과 `WWW-Authenticate: Bearer`.
4. 쿼리 파라미터 토큰은 받지 않습니다. 토큰은 로그에 남기지 않습니다.

**nginx** (`docker/nginx.conf`에 추가)

```nginx
location = /mcp {
    set $app_upstream http://app:9000;
    proxy_pass $app_upstream;
    proxy_http_version 1.1;
    proxy_set_header Host $host;
    proxy_set_header Connection "";
    proxy_buffering off;
    proxy_read_timeout 120s;
}
```

### 4.3 MCP 도구

| 도구 | 입력 | 힌트 | 설명 |
|---|---|---|---|
| `run_task` | `instruction`(문자열, 필수, 최대 20000자), `chat_id`(정수, 선택: 이어갈 대화), `wait_seconds`(0~55, 기본 50), `client`(선택, 이후 추가: 작업할 PC 이름) | destructive, openWorld | 작업을 맡기고 최대 `wait_seconds` 동안 결과를 기다림 |
| `get_task` | `task_id`(필수), `wait_seconds`(0~55, 기본 50) | readOnly | 작업 상태·결과. 실행 중이면 최대 `wait_seconds` 대기 |
| `respond_approval` | `task_id`(필수), `approval_id`(필수), `approved`(필수), `reason`(선택, 최대 500자) | destructive | 대기 중인 위험 작업 승인·거절. 거절 사유는 엠마에게 그대로 전달 |
| `cancel_task` | `task_id`(필수) | idempotent | 대기 중이면 제거, 실행 중이면 중단 |
| `list_chats` | `limit`(1~50, 기본 20), `offset`, `client_type`(선택) | readOnly | 3.3의 대화 목록 |
| `get_chat_history` | `chat_id`(필수), `limit`(1~200, 기본 10), `include_tools`(기본 false), `max_result_chars`(100~20000, 기본 2000) | readOnly | 3.3의 대화 이력. `include_tools`면 도구 호출 인자와 결과까지 (감독·검증용) |
| `list_clients` | 없음 | readOnly | (이후 추가) `pa host`로 연결된 PC 목록 (mcp-host-design.md 4.4) |

- `run_task`·`respond_approval`의 힌트는 어노테이션 상수라 설정과 무관하게 `destructiveHint=true`로 둡니다. 호출하는 쪽(예: Claude Code)이 사람에게 확인하도록 보수적으로 둡니다.
- 도구 설명에는 이 에이전트가 할 수 있는 일(서버 작업 공간 파일, 원격 서버 점검, 하위 에이전트), 승인 절차, "최종 보고를 `tool_calls`·`approvals`와 대조해 검증할 것", "잘린 인자(`arguments_truncated`)는 승인하지 말 것"을 적습니다.

**작업 결과 형식** (`run_task`, `get_task`, `cancel_task` 공통)

```json
{
  "task_id": "7d1c…",
  "status": "completed",
  "chat_id": 51,
  "result": "최종 응답 텍스트 (completed일 때)",
  "error": {"code": "LOOP_LIMIT", "message": "…"},
  "tool_calls": [{"name": "file_read", "ok": true}, {"name": "ssh_exec", "ok": false, "error": "REJECTED"}],
  "pending_approval": {
    "approval_id": "a91c…",
    "tool_name": "file_edit",
    "arguments": {"path": "calc.py", "old_str": "… / expense * 100", "new_str": "… / income * 100"},
    "arguments_truncated": false,
    "requested_at": "…", "expires_at": "…"
  },
  "approvals": [
    {"approval_id": "5be0…", "tool_name": "file_write", "approved": false, "reason": "README 전체를 덮어쓰지 말 것",
     "decided_by": "caller", "decided_at": "…"}
  ],
  "created_at": "…", "started_at": "…", "finished_at": "…",
  "client": "macbookpro-CodeAgent-Emma",
  "progress": {"phase": "tool_call", "tool": "file_write", "output_chars": 8200, "model_calls": 3, "updated_at": "…"}
}
```

- (이후 추가) `client`: 작업 호스트에서 실행한 작업일 때만. `progress`: `running`·`waiting_approval`일 때만, 단계(`waiting_model`·`prompt`·`reasoning`·`text`·`tool_call`·`tool_running`)와 받은 글자 수·갱신 시각(model-streaming-design.md 4.7). 저장은 단계가 바뀔 때와 5초마다라서 글자 수는 최대 5초 늦습니다.
- (2026-10-20 추가, `09_엠마_피드백_2_개선안.md`) `run_task`에 `commands`(서버가 모델 없이 차례로 실행할 셸 명령, `client` 필요)·`stop_on_error`·`command_timeout_sec`·`stop_when`(셸 stdout의 줄이 맞으면 모델을 다시 부르지 않고 끝냄)·`output_tail_lines`, `get_task`·`respond_approval`에 `output_tail_lines`. `instruction`은 `commands`가 없을 때만 필수입니다.
- (2026-10-20 추가) 셸 도구의 `tool_calls` 항목: `{"name": "shell_exec", "ok": true, "cmd": "#2", "exit_code": 1, "output_chars": 5120, "output": "…", "stderr": "…", "approval": "commands와 일치"}`. `cmd`는 `commands`·`approve_commands`의 번호(목록에 없으면 명령 앞 200자), `output`·`stderr`는 `output_tail_lines`줄(기본: `commands`면 20, 아니면 0). 메인 루프 호출의 자동 승인은 `approvals`에 넣지 않고 `approval`(사유)로 붙입니다. 끝난 작업에는 미리 승인한 명령 중 부르지 않은 번호가 `unexecuted_commands`로, `progress`에는 생각·답의 끝 200자가 `preview`로 붙습니다.

| status | 의미 |
|---|---|
| `queued` | 대기열에서 순서를 기다리는 중 |
| `running` | 실행 중 |
| `waiting_approval` | 위험 도구 승인 대기. `pending_approval` 포함. `respond_approval`로 응답 |
| `completed` | 완료, `result` 포함 |
| `failed` | 실패, `error.code`: LOOP_LIMIT, COMMAND_FAILED(이후 추가: `commands`의 명령 실패), MODEL_UNAVAILABLE, MODEL_TIMEOUT, MODEL_OUTPUT_LIMIT, REQUEST_TIMEOUT, CONTEXT_EXCEEDED, INTERNAL_ERROR, INTERRUPTED, CLIENT_NOT_CONNECTED |
| `cancelled` | `cancel_task`로 중단 |

- 결과는 MCP `structuredContent`와, 이를 직렬화한 텍스트 콘텐츠를 함께 반환합니다(구조화 출력을 지원하지 않는 클라이언트 호환).
- 입력 오류, 없는 `task_id`·`chat_id`, `BUSY`(같은 대화 처리 중 또는 대기열 가득 참)는 도구 오류(`isError: true`)로 반환합니다.
- `error`, `result`, `pending_approval`은 해당할 때만 포함합니다. `tool_calls`는 작업 중 실행한 도구(worker 내부 제외)의 이름과 성공 여부·오류 코드, `approvals`는 승인 결정 기록(`decided_by`: caller / auto / timeout)입니다.
- `pending_approval.arguments`는 JSON으로 해석되면 객체, 아니면 원본 문자열입니다. 전체가 50,000자를 넘으면 자르고 `arguments_truncated: true`로 표시합니다.
- `run_task`·`get_task`는 `wait_seconds` 중이라도 상태가 `waiting_approval`이 되면 **즉시** 반환합니다(호출자가 바로 응답할 수 있게).

**감독용 이력 형식** (`get_chat_history`, `include_tools: true`)

```json
{"chat_id": 51, "messages": [
  {"role": "user", "text": "calc.py 버그 고쳐줘", "created_at": "…"},
  {"role": "assistant", "text": null, "tool_calls": [{"id": "c1", "name": "file_read", "arguments": "{\"path\":\"calc.py\"}"}], "created_at": "…"},
  {"role": "tool", "tool_call_id": "c1", "name": "file_read", "result": "import sys…", "result_chars": 412, "result_truncated": false, "created_at": "…"},
  {"role": "assistant", "text": "수정했습니다 …", "created_at": "…"}
]}
```

### 4.4 작업 실행 (`McpTaskService`)

1. 인자 검증. `chat_id`가 있으면 사용자 소유 확인(CHAT_NOT_FOUND), 없으면 `client_type = "mcp"`로 새 대화 생성
2. `ChatLocks.tryLock(chatId)` 실패 → BUSY. 대기열이 가득 차면 잠금을 풀고 BUSY
3. Redis에 작업 저장(`queued`) 후 MCP 전용 실행기(스레드 `max-concurrent-tasks`개)에 제출
4. 실행 시작 → `running`. `OrchestratorService.handle(ctx, instruction, observer)`를 `agent.mcp.task-timeout`과 함께 실행 (승인 대기 시간이 포함되므로 웹·CLI의 `loop.request-timeout`보다 길게)
   - `SessionContext`: sessionId `mcp-{task_id}`, `ClientInfo` type `mcp`, 모델은 `agent.default-model`
   - `observer`로 TOOL 메시지를 받아 `tool_calls`를 기록 (`OrchestratorService.handle`에 관찰자 인자를 받는 오버로드 추가)
5. 완료·실패·취소 상태와 결과 저장, 대화 잠금 해제, Redis 키 TTL `task-ttl` 설정
6. `run_task`·`get_task`는 메모리의 `CompletableFuture`를 최대 `wait_seconds` 기다린 뒤 Redis의 현재 상태를 반환

- Redis 작업 Hash 필드: `task_id`, `status`, `chat_id`, `instruction`(앞 2000자), `created_dt`, `started_dt`, `finished_dt`, `result`, `error_code`, `error_message`, `tool_calls`(JSON), `pending_approval`(JSON), `approvals`(JSON)
- **승인 대기**: 4.5의 정책으로 승인이 필요하면 `McpApprovalGateway`가 상태를 `waiting_approval`로 바꾸고 `pending_approval`을 저장한 뒤, 대기 중인 `run_task`·`get_task`를 깨우고 `respond_approval`(또는 `approval-timeout`)을 기다립니다. 결정되면 `approvals`에 기록하고 `running`으로 돌아갑니다.
- **재시작 처리**: Redis에는 `queued`/`running`인데 메모리에 없는 작업(서버 재시작으로 사라짐)은 조회 시 `failed`/`INTERRUPTED`로 바꿔 저장하고 반환합니다. 대화에 남은 미완료 tool_call은 기존 `loadHistory` 보정이 처리합니다.
- **취소**: `queued`면 실행기에서 제거, `running`이면 `Future.cancel(true)` (기존 요청 취소와 동일한 인터럽트 흐름).
- MCP 작업에는 WebSocket 연결이 없으므로 상태 알림(`wsSender.status`)은 전송되지 않습니다(기존 동작대로 연결이 없으면 무시).

### 4.5 위험 도구 정책

- `ToolDispatcher`: 세션의 `ClientInfo`가 `mcp`이고 SERVER 도구가 `dangerous()`이면
  1. `auto-approve-tools`에 있으면 승인 없이 실행 (`approvals`에 `decided_by: auto`)
  2. `approval-mode: caller`면 호출자 승인 대기 → 승인되면 실행, 거절·시간 초과면 `REJECTED`
  3. `approval-mode: deny`면 `REJECTED` ("MCP 작업에서는 허용되지 않은 도구입니다: {name}")
- 승인 경로 일반화: 기존 `ApprovalService`(WebSocket)와 새 `McpApprovalGateway`가 같은 인터페이스(`requestAndWait(session, call) → ApprovalDecision(approved, reason)`)를 구현하고, `ToolDispatcher`는 세션 유형으로 고릅니다.
- 거절 결과에는 사유와 **"이 작업은 실행되지 않았습니다(변경 없음)"**를 함께 넣습니다: `{"error":"REJECTED","message":"요청자가 승인하지 않았습니다: {reason}. 이 작업은 실행되지 않았습니다(변경 없음)."}` (9장 실측 반영)
- worker 내부 도구에도 같은 세션 규칙이 적용됩니다.
- 승인 대기 중 `cancel_task` → 대기 중단, 도구 미실행, 작업 `cancelled`. 승인 대기 중 서버 재시작 → 작업 `failed`/`INTERRUPTED`(4.4 재시작 처리).
- 거절되면 웹·CLI와 같이 작업은 도구 없이 결과를 보고하고 끝납니다(`completed`, `tool_calls`에 REJECTED·SKIPPED). 다른 방법으로 진행하려면 호출자가 거절 사유를 반영한 지시로 같은 `chat_id`에 새 `run_task`를 보냅니다. 엠마가 스스로 다른 도구로 우회하는 것을 막기 위함입니다(9장 실측).
- 모든 MCP 작업은 대화로 저장되므로 웹·CLI의 대화 목록(유형 `mcp`)에서 무엇을 했는지 확인할 수 있습니다.

### 4.6 시스템 프롬프트 (`prompts/main-mcp.md`)

```text
당신의 이름은 엠마(Emma)이며, 사용자의 개인 서버에서 동작하는 에이전트입니다. 이번 요청자는 사람이 아니라 다른 AI 에이전트입니다.

- 자신을 소개하거나 이름을 물으면 "엠마(Emma)"라고 소개합니다. 사용하는 모델이나 개발사 이름으로 소개하지 않습니다.
- 요청자가 사용한 언어로 답변합니다.
- 결과는 요청자가 바로 활용할 수 있도록 정확하고 간결하게 보고합니다: 수행한 작업, 변경한 파일, 확인한 사실, 실패한 부분과 원인.
- 파일 경로는 서버 작업 공간 기준 상대 경로를 사용합니다.
- 여러 단계의 파일 작업은 worker_file에, 원격 서버 점검·조작은 worker_server에 위임할 수 있습니다.
- 도구 결과에 error가 있으면 원인을 확인하고 다른 방법을 시도하거나 결과에 설명합니다.
- 파일 쓰기·수정, ssh 명령 같은 위험한 작업은 요청자의 승인을 거쳐 실행됩니다.
- 도구 결과에 error가 있으면(REJECTED 포함) 그 작업은 실행되지 않은 것입니다. 실행했다고 보고하지 않습니다.
- REJECTED는 요청자가 승인하지 않은 작업입니다. 사유를 확인하고, 인자나 도구를 바꿔 같은 목적의 작업을 다시 시도하지 말고 결과에 명시합니다. 사유에 수정 방향이 있으면 결과에 다른 방법을 제안합니다.
- 요청이 모호하면 추측해서 위험한 작업을 하지 말고, 필요한 정보를 결과에 질문으로 남깁니다.
```

### 4.7 연결 방법 (다른 에이전트 쪽, 예시)

- 다른 에이전트가 실행되는 PC는 같은 tailnet에 있어야 합니다(Tailscale).
- Claude Code
  ```bash
  claude mcp add --transport http personal-agent http://<서버 Tailscale IP>:8088/mcp \
    --header "Authorization: Bearer <MCP_ACCESS_TOKEN>"
  ```
- Codex (`~/.codex/config.toml`)
  ```toml
  [mcp_servers.personal-agent]
  url = "http://<서버 Tailscale IP>:8088/mcp"
  bearer_token_env_var = "PERSONAL_AGENT_MCP_TOKEN"
  ```
- 클라이언트별 설정 문법은 각 도구의 최신 문서를 기준으로 확인합니다(M4에서 실제 연결로 검증).
- Claude Code에서는 `run_task`·`respond_approval` 호출 전에 사용자 허락을 묻습니다(권한 설정에 따름). 따라서 "사용자 → Claude Code(지시·승인·검토) → 엠마(실행)" 구조에서 사람이 언제든 개입할 수 있습니다.

### 4.8 보안

| 위험 | 대응 |
|---|---|
| MCP 토큰 유출 | 웹 토큰과 분리. `.env`에서 바꾸고 app만 재시작하면 즉시 폐기. 로그·응답에 토큰 미출력 |
| 다른 에이전트가 위험한 작업 요청 | 위험 도구는 호출자 승인 필수(기본), 자동 허용 목록은 기본 비어 있음. `run_task`에 destructive 힌트 |
| 감독 에이전트가 무분별하게 승인 | `respond_approval`에 destructive 힌트(클라이언트가 사람에게 확인), 모든 결정을 `approvals`에 기록, 잘린 인자는 승인하지 말라고 도구 설명에 명시, 필요하면 `approval-mode: deny`로 전환 |
| 엠마의 거짓 보고 | 최종 보고와 `tool_calls`·`approvals`·상세 이력을 대조해 검증 (9장 실측) |
| 브라우저 경유 공격(DNS rebinding) | `Origin` 헤더 검사 + Bearer 토큰 |
| 과부하·폭주 | 동시 1개, 대기열 10개, 초과 시 BUSY. 요청 타임아웃(10분)·최대 반복 횟수 기존 적용 |
| 지시문에 섞인 프롬프트 인젝션 | 사용자 입력과 동일하게 취급. 위험 도구 정책으로 피해 범위 제한 |
| 외부 노출 | 8088은 Tailscale IP에만 바인딩(기존). tailnet 밖에서는 접근 불가 |

### 4.9 감독 흐름 예 (Claude Code → 엠마)

```text
사용자: "엠마한테 calc.py 저축률 버그 고치게 하고 검토해줘"
1. run_task("calc.py의 저축률 계산 버그를 고쳐줘")
   → waiting_approval, pending_approval = file_edit(calc.py, "/ expense" → "/ income")
2. Claude Code: 인자 검토 → 주석의 공식(잔액/수입)과 일치 → respond_approval(approved=true)
3. get_task → completed, result "수정했습니다", tool_calls [file_read ✔, file_edit ✔], approvals [caller 승인]
4. 검증: get_chat_history(include_tools) 또는 file_read로 실제 변경 확인 → 사용자에게 보고
   (만약 result는 "수정했다"인데 tool_calls의 file_edit가 REJECTED라면 거짓 보고로 판단)
```

---

## 5. 설정·배포 변경

- `.env.example`에 `MCP_ACCESS_TOKEN=` 추가(비우면 MCP 비활성). 생성: `openssl rand -hex 32`
- `docker/nginx.conf`에 `/mcp` 위치 추가(4.2). 배포 스크립트가 nginx를 reload하므로 별도 작업 없음
- Flyway V3(3.1)는 컬럼·인덱스 추가만 하므로 롤백 호환
- 배포 가이드에 "MCP 연결" 절을 추가하고 README에 사용법 요약

---

## 6. 구현 순서와 완료 기준

| Phase | 구현 내용 | 완료 기준 |
|---|---|---|
| D1. 서버 목록·이력 | V3, 제목 설정, `ChatService.list/history`, `ChatLocks`, `chat.list`/`chat.history`, `workspace.key` | H1~H6 통과, 기존 테스트 전부 통과 |
| D2. CLI | `pa chats`, `-c`, `--resume` 선택 화면, `/chats`, `/resume`, 이전 대화 표시 | P11~P14 통과(세 OS CI) |
| D3. 웹 | 목록·이어가기·이전 대화 표시 | 로컬 서버(가짜 모델)에서 목록 → 선택 → 이전 대화 표시 → 이어서 대화 수동 확인 |
| M1. MCP 기반 | 스타터 의존성, Stateless 설정, `McpAuthFilter`, nginx `/mcp`, 도구 6종 등록(빈 구현) | C1~C2 통과 |
| M2. MCP 작업 | `McpTaskService`, Redis 저장, 실행기·대기열, `deny`·자동 허용 정책, `main-mcp.md`, 관찰자 오버로드 | C3~C10 통과 |
| M3. 감독 | 승인 경로 일반화(`ApprovalDecision`), `McpApprovalGateway`, `waiting_approval`·`respond_approval`, `approvals` 기록, `get_chat_history`의 `include_tools` | C11~C16 통과 |
| M4. 배포·문서 | `.env.example`, 배포 가이드·README, `production` 배포 | 실제 Claude Code에서 `run_task` → `waiting_approval` → `respond_approval` → `get_task`로 결과 수신, 상세 이력으로 실제 변경 검증 |

## 7. 테스트

### 7.1 서버: 대화 목록·이력

| ID | 시나리오 | 기대 결과 |
|---|---|---|
| H1 | 대화 여러 개 생성 후 `chat.list` | 최근 활동순, 다른 사용자 대화·빈 대화 제외, `limit`/`offset`/`has_more` 정확 |
| H2 | `client_type`, `workspace_key` 필터 | 해당 대화만 반환 |
| H3 | 첫 USER 메시지 저장 | `title` 설정(공백 정리, 100자), 이후 메시지로 바뀌지 않음 |
| H4 | V2 상태 데이터에 V3 적용 | 기존 대화 `title`이 첫 USER 메시지로 채워짐 |
| H5 | `chat.history` | USER·텍스트 있는 ASSISTANT만, 최근 N개 시간순. 세션 없이 보내면 SESSION_NOT_STARTED |
| H6 | 같은 대화를 두 연결에서 동시에 `chat.send` | 두 번째는 BUSY, `chat.list`의 `running`이 true |

### 7.2 CLI (`node --test`, 가짜 WebSocket)

| ID | 대상 | 검증 내용 |
|---|---|---|
| P11 | `pa chats` | `chat.list`에 `workspace_key` 필터, `--all`이면 필터 없음, 표 출력·상대 시간 |
| P12 | `pa -c` | 같은 `workspace_key`의 최신 cli 대화로 `session.start`, 없으면 새 대화 |
| P13 | `--resume` 선택 | 번호 입력 → 해당 chat_id, Enter → 새 대화, 잘못된 번호 재질문, TTY 아니면 오류 |
| P14 | 이전 대화 표시 | `chat.history` 렌더링, 500자 자르기, 제어 문자 제거 |

### 7.3 MCP (Testcontainers + FakeModelStrategy + MCP Java SDK 클라이언트)

| ID | 시나리오 | 기대 결과 |
|---|---|---|
| C1 | 토큰 없음·틀림 / `Origin` 헤더 / 토큰 미설정 | 401 / 403 / 401, 올바른 토큰이면 `initialize` 성공 |
| C2 | `tools/list` | 6개 도구(이후 7개), 입력 스키마, `run_task`·`respond_approval` destructive 힌트 |
| C3 | `run_task` 즉시 완료 | `completed`, `result`, `chat_id`. 대화 `client_type=mcp`, 제목은 instruction |
| C4 | `wait_seconds=0` | `queued`/`running` + `task_id` → `get_task(wait)` → `completed` |
| C5 | 위험 도구 호출 (`deny` 모드·자동 허용) | `deny`면 `REJECTED`(`tool_calls`에 표시), `auto-approve-tools`에 있으면 승인 없이 실행(`decided_by: auto`) |
| C6 | `cancel_task` | `cancelled`, 다음 요청에서 누락 tool_call이 INTERRUPTED로 보정 |
| C7 | `chat_id`로 이어가기 | 이전 이력이 모델 호출에 포함 |
| C8 | 같은 대화에 진행 중 작업(MCP·웹) | BUSY 도구 오류 |
| C9 | 대기열 초과 | BUSY 도구 오류 |
| C10 | Redis에 `running`이지만 메모리에 없는 작업 | `get_task`가 `failed`/`INTERRUPTED` |
| C11 | `caller` 모드에서 위험 도구 | `run_task`가 `wait_seconds` 전에 `waiting_approval` + `pending_approval`(도구·인자) 반환 → `respond_approval(true)` → `get_task` → `completed`, 도구 실행됨, `approvals` 기록 |
| C12 | 거절 + 사유 | 엠마의 TOOL 결과에 `REJECTED`, 사유, "실행되지 않았습니다" 포함. 도구 미실행, 작업은 계속 진행 |
| C13 | 승인 대기 시간 초과 | `REJECTED`, `decided_by: timeout` |
| C14 | 승인 대기 중 `cancel_task` | `cancelled`, 도구 미실행 |
| C15 | 다른 작업의 `approval_id`, 이미 처리된 승인 | 도구 오류, 대기 중인 승인에 영향 없음 |
| C16 | `get_chat_history(include_tools)` | 도구 인자·결과(`max_result_chars`로 자름, `result_truncated` 표시) 포함. 기본값이면 미포함 |

---

## 8. 구현 전 확인할 것

- Spring AI 2.0.1 Stateless 모드에서 `@McpTool(generateOutputSchema = true)`의 `structuredContent` 동작. 기대와 다르면 텍스트(JSON 문자열)만 반환하고 노트에 기록합니다.
- `spring.ai.mcp.server.request-timeout`(기본 20초)이 도구 실행 시간에 적용되는지. 적용되면 `max-wait`보다 크게(예: 90초) 설정합니다.
- Claude Code·Codex의 MCP 도구 호출 제한 시간 기본값. `default-wait`(50초)가 그보다 작은지 확인합니다.
- `spring-ai-starter-mcp-server-webmvc`의 자동 구성이 기존 Spring AI 모델 자동 구성 비활성화 설정(`spring.ai.model.*=none`)과 충돌하지 않는지.

## 9. 위험과 선행 과제

- **실측 (2026-10-12, Gemma 4 26B A4B, `pa -p` 비대화형)**: 폴더 확인·README 요약(51초), TODO 검색(10초), 버그 분석(31초)은 도구 선택·인자·결과 모두 정확했습니다. 반면 "버그를 직접 고쳐줘"에서는 `file_edit`가 승인 없이 실행하는 모드라 거절됐는데도 **한 번 더 시도한 뒤 "수정했습니다"라고 보고**했습니다(파일은 변경 없음). 이 설계의 승인 위임과 상세 이력, 4.5의 거절 메시지 문구와 4.6의 프롬프트 규칙은 이 결과를 반영한 것입니다. 같은 거절 문구·프롬프트 보강은 웹·CLI에도 적용하는 것을 권장합니다(MCP와 별개로 먼저 적용 가능).
- **긴 대화의 컨텍스트**: 이어가기와 MCP 작업 누적으로 긴 대화가 늘어납니다. 모델 입력은 `ContextFitter`가 토큰 예산(컨텍스트 32k 기준 60%)에 맞춰 줄이고, 그래도 초과하면 `CONTEXT_EXCEEDED`로 안내합니다(구현 완료). 오래된 도구 결과는 생략되므로, 긴 대화를 이어갈 때 모델이 이전 파일 내용을 다시 읽어야 할 수 있습니다.
- **모델 동시 호출**: MCP 작업과 웹·CLI 요청이 동시에 모델을 호출할 수 있습니다. llama-server의 동시 처리 설정(`--parallel`)에 따라 응답이 느려지거나 요청별 컨텍스트가 줄 수 있으므로, 실제 사용 후 `max-concurrent-tasks`와 llama 설정을 조정합니다.

## 10. 결정이 필요한 사항 (지시가 없으면 기본값으로 진행)

| 항목 | 기본값 | 대안 |
|---|---|---|
| MCP 작업의 위험 도구 | 호출자 승인 위임 (`caller`) | 전부 거절 (`deny`) / 일부 자동 허용 (`auto-approve-tools`) |
| 승인 대기 시간 | 10분 (MCP 작업 전체 30분) | 더 짧게 / 더 길게 |
| MCP 동시 작업 | 1개 (대기열 10개) | 2개 이상 |
| MCP 토큰 | 웹 토큰과 별도 | 같은 토큰 사용 |
| `pa` 기본 동작 | 새 대화 (이어가려면 `-c`) | 이 폴더의 마지막 대화 자동 이어가기 |
| 웹 목록 | 연결 후 최근 20개 + 새 대화 버튼 | 더 보기(페이지) 포함 |
