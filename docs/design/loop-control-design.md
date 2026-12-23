# 루프 보강 상세 설계서 (구현용): 생략 기록, MCP 작업 재시작·중복 방지, worker 묶음, 도구 집합, 실행 중 끼워 넣기

> [agent-platform-ideas.md](../research/agent-platform-ideas.md)의 제안 순서 4번(C1 → C3 → W1 → C5 → C4)을 구현하기 위한 설계입니다.
>
> **구현 상태 (2026-11-18)**: 전부 구현. 서버 테스트 398개, CLI 테스트 133개 통과(CLI의 Windows 전용 3개는 macOS에서 건너뜀). 실제 Gemma로는 확인하지 않았습니다. 구현하며 정한 것은 `IMPLEMENTATION_NOTES.md`의 "루프 보강".
> 기존 상세 설계서 0장(구현 에이전트 지침)을 그대로 적용하고, 결정 사항은 `docs/architecture/IMPLEMENTATION_NOTES.md`에 기록합니다.

## 1. 개요

| 항목 | 문제 | 완료 기준 |
|---|---|---|
| C1 생략 기록 | 컨텍스트가 차서 오래된 대화를 통째로 빼면 흔적이 없어, 엠마가 "아까 고친 파일"을 모릅니다 | 뺀 대화의 요청 앞부분과 쓴 도구를 모델 없이 한 줄로 남김. 현재 요청의 첫 사용자 메시지는 어떤 단계에서도 줄지 않음 |
| C3 MCP 재시작·중복 | 배포로 서버가 재시작하면 대기 중이던 작업까지 `INTERRUPTED`가 됩니다. 응답을 못 받은 호출자가 `run_task`를 다시 보내면 같은 일이 두 번 실행됩니다 | 대기 중이던 작업은 재시작 뒤 이어 실행. `run_task`의 `idempotency_key`가 같으면 기존 작업을 돌려줌 |
| W1 worker 묶음 | worker에 넘길 때 부모가 읽은 내용을 지시에 섞어야 하고, 작업이 여러 개면 부모가 worker를 여러 번 불러 단계를 씁니다 | worker 호출에 `context`와 `tasks`(최대 5개, 차례로). 자식 보고 형식 고정 |
| C5 도구 집합 | MCP 작업은 서버의 모든 도구를 받아 프롬프트가 길고, 읽기만 맡길 방법이 호스트(`--read-only`)에만 있습니다 | `run_task`의 `tools`로 도구 이름·`*` 패턴·이름 붙인 묶음을 골라 그 작업에서만 씀(정의와 실행 둘 다) |
| C4 끼워 넣기 | 요청 중에 방향을 바꾸려면 취소하고 다시 보내야 합니다(`BUSY`). 다시 시작하면 프롬프트를 다시 처리합니다 | 실행 중 입력은 `chat.steer`로 보내 다음 모델 호출 전에 사용자 메시지로 들어감. `pa`·웹 |

범위 외:
- C1의 모델 요약(선택 항목): 요약 한 번에 Gemma로 10초 안팎이 들어 넣지 않습니다.
- C3에서 실행 중이던 작업 이어 하기: 도구가 무엇을 했는지 알 수 없어 지금처럼 `INTERRUPTED`.
- C4의 대기열 모드(끝난 뒤 보내기)와 승인 대기 중 끼워 넣기: 웹 승인 창은 입력을 막고, `pa`의 승인 질문은 입력을 답으로 받습니다. MCP 작업에는 끼워 넣기가 없습니다.

---

## 2. 생략 기록 (C1)

`ContextFitter`가 2단계(오래된 대화 통째로 빼기)에서 뺀 메시지들로 한 줄을 만들어, 남은 첫 사용자 메시지 앞에 붙입니다. 따로 메시지를 끼우지 않는 것은 Gemma 채팅 템플릿이 같은 역할의 연속을 거부할 수 있어서입니다. 원본 이력(DB)은 바꾸지 않습니다.

```text
[앞의 대화 3개는 컨텍스트 한도로 뺐습니다. 요청: "ThirstSwap 빌드해", "로그에서 FF017898 찾아", "Papyrus.2.log 정리" · 도구: file_edit 3회(Source/TS_Swap.psc, a.py), shell_exec 2회]

<남은 첫 사용자 메시지>
```

- 요청: 뺀 대화의 사용자 메시지 앞 40자, 최근 것 5개까지(최근 순).
- 도구: 이름별 횟수. `file_*`는 `path`를 3개까지 함께.
- 전체 500자까지. 빼지 않았으면 붙이지 않습니다.
- 현재 요청의 첫 사용자 메시지는 1~4단계 어디서도 지우거나 자르지 않습니다(테스트로 고정).

---

## 3. MCP 작업 재시작·중복 방지 (C3)

### 3.1 대기 작업 이어 실행

| Redis | 내용 |
|---|---|
| `agent:mcp_task_spec:{task_id}` | 원래 요청 JSON: 지시 전체, `chat_id`, `client`, 반복 한도, 미리 승인 범위, `commands`·`stop_on_error`·`command_timeout_sec`·`stop_when`·`output_tail_lines`, `tools`. TTL은 작업 Hash와 같음 |
| `agent:mcp_queue` | 대기 중인 `task_id` 목록(넣은 순서). 실행을 시작하거나, 대기 중 취소되거나, 넣지 못했으면 뺌 |

- 서버가 시작되면(`ApplicationReadyEvent`) 목록 순서대로, 작업 Hash가 아직 `queued`이고 요청 JSON이 있는 작업을 다시 만들어 실행기에 넣습니다(대화 잠금도 다시 잡음). 그렇지 않은 것은 목록에서 뺍니다.
- 작업 호스트 작업은 시작할 때 호스트를 예약합니다. 재시작 직후에는 `pa host`가 다시 연결되기 전일 수 있어, 이어 실행한 작업은 호스트가 연결·예약될 때까지 60초 기다리고, 그래도 없으면 지금처럼 `CLIENT_NOT_CONNECTED`.
- `running`·`waiting_approval`이던 작업은 지금처럼 조회할 때 `failed`/`INTERRUPTED`.

### 3.2 `idempotency_key`

- `run_task`의 선택 입력. 1~100자 `[A-Za-z0-9._:-]`.
- `agent:mcp_task_key:{key}` → `task_id` (작업 보관 기간 동안). 같은 키가 오면 새 작업을 만들지 않고 그 작업의 지금 상태를 `get_task`처럼(최대 `wait_seconds` 기다려) 돌려줍니다.
- 도구 설명: "응답을 받지 못해 다시 보낼 때 같은 키를 주면 두 번 실행되지 않습니다".

---

## 4. worker 묶음 (W1)

worker 도구 입력:

```json
{"task": "…", "context": "부모가 이미 읽은 내용·제약 (선택)", "tasks": ["…", "…"]}
```

- `task`나 `tasks` 중 하나가 필요합니다. `tasks`는 1~5개, 차례로 실행합니다(llama-server 슬롯이 1개라 동시에 해도 빠르지 않음).
- 자식의 첫 사용자 메시지 = 작업 + (`context`가 있으면) `\n\n[상위 에이전트가 준 정보]\n` + `context`.
- `tasks` 결과: `[1/3] <결과>\n\n[2/3] <결과>…`. 하나가 실패해도 나머지를 합니다(결과에 그 오류).
- worker 프롬프트(`worker-file`·`worker-server`)의 보고 형식: "바꾼 것 / 확인한 사실 / 하지 못한 것과 이유"를 짧게.
- 메인 프롬프트: "서로 관계없는 여러 작업은 tasks로 한 번에, 이미 읽은 내용·제약은 context에".

---

## 5. 도구 집합 (C5)

```yaml
agent:
  mcp:
    toolsets:
      read-only: [file_list, file_read, file_search, chat_search, chat_read, skill_view]
      code: ["file_*", shell_exec, process, worker_file, chat_search, chat_read, skill_view]   # process: 2026-11-18 백그라운드 명령
      server: [ssh_exec, worker_server, "file_*", chat_search, chat_read, skill_view]
```

- `run_task`의 `tools`(선택): 항목마다 도구·worker 이름, `*`가 든 패턴(`file_*`), 또는 묶음 이름. 주지 않으면 지금처럼 전부.
- 아무 도구와도 맞지 않는 항목이 있으면 `INVALID_ARGUMENT`와 쓸 수 있는 묶음·도구 이름.
- 걸러진 도구는 모델에 정의를 보내지 않고, 불러도 `UNKNOWN_TOOL`. worker도 같은 규칙이며, worker 안의 도구도 걸러집니다(예: `tools: [worker_file, file_read]`면 그 worker는 쓰기 도구가 없음).
- 작업 호스트에서는 호스트가 선언한 도구와의 교집합입니다. 서버 정책(`approval-mode: deny` 등)은 그대로입니다.
- 세션 정보(`SessionContext`)에 담아, 도구 구성(`SessionToolsResolver`)과 분기(`ToolDispatcher`)가 같은 기준을 씁니다.

---

## 6. 실행 중 끼워 넣기 (C4)

| 방향 | 메시지 |
|---|---|
| 서버 → 클라이언트 | `session.started.features`에 `chat.steer` |
| 클라이언트 → 서버 | `chat.steer {"text": "…"}` (지원한다고 알린 서버에만) |

- 서버: 그 세션의 요청이 실행 중이면 대기열에 넣고, 아니면 `STEER_NOT_APPLIED`("진행 중인 요청이 없어 끼워 넣지 못했습니다. 다시 보내세요: <말>"). 클라이언트는 `error`를 받으면 기다리던 요청을 끝내므로, 요청의 끝과 구분하려고 따로 코드를 둡니다(클라이언트는 이 코드면 표시만 하고 기다림을 이어 감).
- 루프: 단계마다 모델을 부르기 전에 대기열의 말을 사용자 메시지로 이력에 넣고 저장합니다(실행 중인 도구는 끝까지). 모델이 도구 없이 끝내려 할 때 대기열에 말이 있으면, 그 답을 저장하고 끼워 넣은 말을 넣은 뒤 한 단계 더 합니다(마지막 단계가 아닐 때).
- 상태: 넣을 때 `agent.status`에 "끼워 넣은 메시지 반영".
- 요청이 끝났는데 남은 말이 있으면(끝나는 순간에 온 경우) 결과(`chat.reply`·`error`)를 보낸 뒤 `error`/`STEER_NOT_APPLIED`로 "끼워 넣은 메시지를 반영하지 못했습니다. 다시 보내세요: …"를 보냅니다.
- 바로 앞 메시지가 사용자 메시지면(요청 직후, 되묻는 말 뒤) 같은 역할이 이어지지 않게 다음 단계로 미룹니다.
- worker 안에서는 받지 않습니다(worker가 끝난 뒤 다음 단계에서 들어감).
- `pa`: 요청 중에 Enter로 보낸 줄(명령 `/…` 제외)은 서버가 지원하면 `chat.steer`, 아니면 지금처럼 끝난 뒤 보냅니다. 화면에 `↪ 진행 중인 작업에 전달: …`.
- 웹: 서버가 지원하면 응답을 기다리는 동안에도 입력·보내기가 열려 있고, 보낸 말은 `chat.steer`로 가며 대화에 "(진행 중에 보냄)"으로 표시합니다.

---

## 7. 테스트

| ID | 내용 |
|---|---|
| L1 | 오래된 대화를 빼면 남은 첫 사용자 메시지 앞에 요청·도구 한 줄(500자 안). 빼지 않으면 없음. 현재 요청의 첫 사용자 메시지는 그대로 |
| Q1 | 서버 시작 때 대기 목록의 `queued` 작업을 원래 요청대로 실행. 실행 중이던 작업은 이어 하지 않음 |
| Q2 | 같은 `idempotency_key`면 같은 `task_id`, 형식이 틀리면 `INVALID_ARGUMENT` |
| W1 | `context`가 자식의 첫 메시지에 붙음, `tasks` 차례 실행과 번호 붙인 결과, `task`·`tasks` 없으면 `INVALID_ARGUMENTS`, 6개 이상이면 오류 |
| T1 | `tools` 묶음·패턴·이름으로 정의가 걸러지고, 걸러진 도구·worker를 부르면 `UNKNOWN_TOOL`, worker 안의 도구도 걸러짐, 맞지 않는 항목은 오류 |
| S1 | 실행 중 `chat.steer`가 다음 모델 호출의 이력에 들어가고 저장됨. 끝내려던 답 뒤에 오면 한 단계 더. 실행 중이 아니면 오류. `features`에 `chat.steer` |
| P1 | `pa`: 요청 중 입력은 지원하면 `chat.steer`, 아니면 대기. 명령은 끼워 넣지 않음 |
