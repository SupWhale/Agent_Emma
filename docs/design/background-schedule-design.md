# 백그라운드 명령·예약 작업 상세 설계서 (구현용)

> [agent-platform-ideas.md](../research/agent-platform-ideas.md)의 제안 순서 5번(T3 → J1)을 구현하기 위한 설계입니다.
>
> **구현 상태 (2026-11-18)**: 전부 구현. 서버 테스트 404개, CLI 테스트 137개 통과(CLI의 Windows 전용 3개는 macOS에서 건너뜀). 실제 Gemma와 실제 원격 서버로는 확인하지 않았습니다. 구현하며 정한 것은 `IMPLEMENTATION_NOTES.md`의 "백그라운드 명령·예약 작업".
> 기존 상세 설계서 0장(구현 에이전트 지침)을 그대로 적용하고, 결정 사항은 `docs/architecture/IMPLEMENTATION_NOTES.md`에 기록합니다.

## 1. 개요

| 항목 | 문제 | 완료 기준 |
|---|---|---|
| T3 백그라운드 명령 | `shell_exec`는 끝날 때까지 기다립니다(최대 20분). 웹·`pa`에서 엠마가 빌드를 직접 돌리면 그동안 아무것도 못 하고, 요청 제한 시간(10분)에 걸립니다 | `shell_exec`의 `yield_sec`가 지나면 명령은 계속 돌고 엠마는 `process_id`를 받음. `process` 도구로 기다리기·로그·중단. 끝나면 대화에 알림 |
| J1 예약 작업 | 정기 점검(백업 확인, 디스크, 빌드)을 사람이 매번 맡겨야 합니다 | MCP 도구로 시간표(cron)를 등록하면 서버가 그 시각에 작업을 실행하고 결과를 그 예약의 대화에 알림으로 남김 |

정한 것(사용자 결정, 2026-11-18):
- 예약은 MCP 도구(`schedule_task`·`list_schedules`·`delete_schedule`)로 등록하고 MySQL 표에 저장합니다.
- 예약으로 실행할 수 있는 것: PC 셸 명령(`pa host`, `commands`), 서버의 `ssh_exec` 명령, 엠마에게 지시(`instruction`, 모델 사용).

범위 외:
- 서버 `ssh_exec`의 백그라운드 실행(원격 프로세스 추적).
- 끝난 백그라운드 명령을 엠마에게 자동으로 알리기. 알림(NOTICE)은 지금처럼 모델에 보내지 않고, 엠마는 `process`로 확인합니다.
- 예약의 놓친 실행 따라잡기(10분 넘게 늦으면 건너뜀), 웹 화면에서 예약 관리, 예약의 `skill`.
- 예약 작업의 사람 승인. 미리 승인한 것만 실행합니다(3.4).

---

## 2. 백그라운드 명령 (T3)

`pa`(대화형)와 `pa host`가 같은 도구 실행기를 쓰므로 둘 다 지원합니다. 웹·서버 작업 공간에는 `shell_exec`가 없습니다.

### 2.1 `shell_exec`의 `yield_sec`

- 선택 입력, 1~120초. 그 안에 끝나면 지금과 같은 결과입니다.
- 넘으면 명령은 계속 돌고 바로 돌려줍니다.

```json
{"running": true, "process_id": "p1", "elapsed_sec": 20, "output_tail": "…출력 끝 20줄(2,000자 안)…"}
```

- 명령 전체 제한 시간은 지금처럼 `timeout_sec`(기본 120초, 최대 1200초)입니다. 넘으면 종료합니다.
- 요청 취소(Ctrl+C)나 다음 요청과 상관없이 계속 돕니다. `pa`를 끝내면 모두 종료합니다.
- 동시에 4개까지(넘으면 `BUSY`). 끝난 것은 최근 20개를 기억합니다.
- 이전 버전 `pa`는 `yield_sec`를 모르므로 지금처럼 끝날 때까지 기다립니다.

### 2.2 `process` 도구

| action | 입력 | 결과 |
|---|---|---|
| `list` | - | `{"processes":[{"process_id","command","running","exit_code","elapsed_sec"}]}` (최근 것부터) |
| `poll` | `process_id`, `wait_sec`(0~120, 기본 30) | 끝날 때까지 최대 `wait_sec` 기다림. 실행 중이면 2.1의 `running` 결과, 끝났으면 `shell_exec`와 같은 결과에 `process_id`. 시간 초과·`kill`로 끝났으면 그 오류(`TIMEOUT`·`CANCELLED`) |
| `log` | `process_id`, `tail_lines`(1~200, 기본 50) | `{"process_id","running","output_tail"}` |
| `kill` | `process_id` | 프로세스 트리 종료. `{"process_id","killed":true}` (이미 끝났으면 `killed: false`) |

- 위험 도구가 아닙니다(승인 없음). 그 `pa`가 시작한 백그라운드 명령만 다룹니다. 없는 id는 `NOT_FOUND`.
- `pa`가 선언하는 도구에 `process`를 더하고 서버 카탈로그에 넣습니다(이전 서버는 채택하지 않음). 읽기 전용 호스트(`--read-only`)에는 없습니다. MCP 도구 묶음 `code`에 `process`를 더합니다.
- 서버는 `process` 호출의 결과를 130초까지 기다립니다.

### 2.3 끝 알림

- 백그라운드 명령이 끝나면 `pa` 화면에 `⏹ 백그라운드 p1 끝남 · exit 0 · 3분 12초 · npm run build`.
- 서버가 `features`에 `process.exited`를 알렸으면 `pa`가 보냅니다.

```json
{"type": "process.exited", "chat_id": 12, "process_id": "p1", "command": "npm run build",
 "exit_code": 0, "error": null, "elapsed_sec": 192, "output_tail": "…끝 5줄…", "output_file": null}
```

- `chat_id`: 대화형 `pa`는 명령을 시작할 때의 대화, `pa host`는 그때 실행 중이던 MCP 작업의 대화(`host.task`의 `started`). 모르면 보내지 않습니다.
- 서버: 그 대화에 알림(NOTICE) `백그라운드 명령 p1 끝남 (exit 0, 3분 12초): npm run build` + 끝 줄을 저장하고, 그 대화를 연 다른 연결(웹 등)에 `chat.notice`를 보냅니다. 보낸 연결에는 보내지 않습니다(`pa`가 이미 표시).

### 2.4 프롬프트 (`main-cli`, `main-mcp-host`)

- 오래 걸리는 명령(빌드·테스트)은 `yield_sec`(예: 20)를 주고 `timeout_sec`를 넉넉히 줍니다. 기다리는 동안 할 일이 없으면 `process`의 `poll`로 기다립니다.
- 몇 분 넘게 걸리면 끝나면 알림이 온다고 답하고 끝냅니다. 나중에 결과는 `process`로 확인하고, 같은 명령을 다시 시작하지 않습니다.

---

## 3. 예약 작업 (J1)

### 3.1 MCP 도구

| 도구 | 하는 일 |
|---|---|
| `schedule_task` | 예약 등록·변경(같은 `name`이면 바꿈). 결과: `{"name","cron","enabled","notify","next_run_at","chat_id"}` |
| `list_schedules` | 예약 목록과 다음 실행 시각, 최근 실행(`last_run_at`, `last_status`, `last_task_id`) |
| `delete_schedule` | 예약 삭제(그 대화는 남음) |

`schedule_task` 입력:
- `name`: 1~64자, 소문자·숫자·`_`·`-`, 소문자나 숫자로 시작.
- `cron`: 5필드(`분 시 일 월 요일`) 또는 `@hourly`·`@daily`·`@weekly`·`@monthly`. 서버 시간대(Asia/Seoul).
- `enabled`(기본 true), `notify`(`always`·`problems`, 기본: `instruction`이 있으면 `always`, `commands`만이면 `problems`).
- `run_task`와 같은 `instruction`, `client`, `server`(3.2), `commands`, `stop_on_error`, `command_timeout_sec`, `stop_when`, `approve_commands`, `approve_paths`, `approve_read_only`, `max_steps`, `tools`. 검사도 같습니다. 다만 `client`는 등록할 때 연결돼 있지 않아도 됩니다(실행할 때 확인).
- `wait_seconds`·`chat_id`·`skill`·`idempotency_key`·`output_tail_lines`는 없습니다.

### 3.2 `run_task`·`schedule_task`의 `server`

- `commands`를 PC 대신 서버에 등록된 원격 서버에서 `ssh_exec`로 실행합니다. 값은 `ssh_exec`의 `host` 별칭.
- `commands`가 있으면 `client`나 `server` 중 하나가 필요합니다. 둘 다는 안 됩니다. `command_timeout_sec`는 `client`와만 씁니다(`ssh_exec`는 서버 설정의 제한 시간).
- 승인·번호(`#n`)·`stop_on_error`·`stop_when`·`unexecuted_commands`는 PC의 `commands`와 같습니다.

### 3.3 저장 (Flyway V5)

```sql
CREATE TABLE schedule (
    pid          BIGINT AUTO_INCREMENT PRIMARY KEY,
    user_id      VARCHAR(50)  NOT NULL,
    name         VARCHAR(64)  NOT NULL,
    cron         VARCHAR(100) NOT NULL,
    spec_json    MEDIUMTEXT   NOT NULL,   -- McpTaskSpec (재시작 이어 실행과 같은 형식)
    notify       VARCHAR(10)  NOT NULL,
    enabled      BOOLEAN      NOT NULL,
    chat_id      BIGINT       NOT NULL,
    next_run_dt  DATETIME     NULL,
    last_run_dt  DATETIME     NULL,
    last_task_id VARCHAR(64)  NULL,
    last_status  VARCHAR(20)  NULL,
    create_dt    DATETIME     NOT NULL DEFAULT CURRENT_TIMESTAMP,
    dt_up        DATETIME     NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
    UNIQUE KEY uk_schedule_user_name (user_id, name)
);
```

- 대화는 등록할 때 하나 만들어(`[예약] <name>`, MCP 유형) 그 예약의 모든 실행과 알림을 담습니다.

### 3.4 실행

- 서버가 30초마다 확인합니다. `next_run_at`이 지났으면 실행하고 다음 시각을 계산합니다.
- 10분 넘게 늦었으면(서버가 꺼져 있었음) 실행하지 않고 `last_status`를 `missed`로 둡니다.
- 직전 실행이 아직 끝나지 않았으면 이번은 건너뜁니다.
- 실행은 MCP 작업과 같습니다(대기열·동시 실행 한도·작업 호스트 예약). `task_id`는 `get_task`로 볼 수 있습니다.
- 승인: 예약 작업에는 승인할 사람이 없습니다. 미리 승인한 범위(`commands`, `approve_*`, 읽기 전용 명령, PC의 항상 허용)가 아니면 기다리지 않고 바로 거절합니다. 거절 사유에 `approve_commands`·`approve_paths`로 미리 승인하라고 적습니다. PC가 `--approve local`이면 PC 앞의 사람이 승인합니다.

### 3.5 알림

- 끝나면(다음 확인 때, 30초 안) `notify`에 따라 그 대화에 알림(NOTICE)을 저장하고 그 대화를 연 연결에 `chat.notice`를 보냅니다.
- `problems`: `completed`가 아니거나, `stop_when`을 줬는데 맞지 않고 끝났을 때. 시작하지 못함(PC 연결 없음, `BUSY`)도 알립니다.
- 글: `⏰ 예약 작업 backup-check: 실패 (COMMAND_FAILED) 명령이 실패해 멈췄습니다 … · task <id>`, 결과가 있으면 앞 500자.

---

## 4. 테스트

| ID | 내용 |
|---|---|
| B1 | `yield_sec` 안에 끝나면 지금과 같은 결과, 넘으면 `running`·`process_id`이고 명령은 계속 돎. 잘못된 값은 `INVALID_ARGUMENTS` |
| B2 | `poll`이 끝날 때까지 기다려 결과, `log` 끝 줄, `kill`, `list`, 4개 넘으면 `BUSY`, 없는 id는 `NOT_FOUND` |
| B3 | 끝나면 `pa`가 `process.exited`를 보냄(서버가 지원할 때만), `pa` 종료 때 모두 종료 |
| B4 | 서버: `process.exited`면 그 대화에 알림 저장, 다른 연결에만 `chat.notice`. 카탈로그의 `process`·`yield_sec`, `features` |
| J1 | `schedule_task` 검사(`cron`·`name`·`commands` 대상·`server` 별칭), 등록하면 `list_schedules`에 다음 실행 시각, 같은 이름이면 바꿈, 삭제 |
| J2 | 때가 되면 실행하고 다음 시각, 10분 넘게 늦으면 `missed`, 직전 실행 중이면 건너뜀 |
| J3 | `notify`: `always`는 항상, `problems`는 실패·`stop_when` 불일치만 알림 |
| J4 | 예약 작업의 위험 도구는 미리 승인되지 않았으면 기다리지 않고 거절 |
| J5 | `run_task`의 `server`+`commands`는 `ssh_exec`로 실행되고 `commands와 일치`로 승인 |
