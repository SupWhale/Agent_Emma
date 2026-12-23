# Hermes Agent·OpenClaw에서 가져올 만한 설계 목록

작성: 2026-11-17. 조사 대상은 Hermes Agent(Nous Research)와 OpenClaw의 공식 문서(조사 시점 기준)입니다. 코드는 읽지 않았고 문서만 읽었습니다. 문서끼리 기본값이 다른 곳은 그 자리에 적었습니다(5장).

목적: 두 플랫폼의 구조와 도구 설계 가운데 엠마(단일 사용자, 로컬 Gemma 4 26B A4B, 컨텍스트 32k, 약 22 tok/s, llama 슬롯 1개)에 맞는 것을 고르고, 운영 피드백([06](../feedback/06_엠마_피드백.md), [08](../feedback/08_엠마_피드백_2.md), [09](../feedback/09_엠마_피드백_2_개선안.md))에서 드러난 문제와 연결합니다. 이 문서는 **후보 목록**이며, 적용 여부와 순서는 결정이 필요합니다. 항목을 구현할 때는 기존 설계서 형식으로 상세 설계와 테스트 기준을 따로 씁니다.

**진행 (2026-11-18)**: 4장의 5번 묶음(T3·J1)도 구현했습니다. 설계는 [background-schedule-design.md](../design/background-schedule-design.md)에 있습니다. 예약은 설정 파일 대신 MCP 도구(`schedule_task`)로 등록해 DB에 두고, PC 셸·원격 서버 `ssh_exec`·엠마 지시 모두 예약할 수 있습니다(사용자 결정). 백그라운드 명령의 끝 알림은 엠마에게 자동으로 전달하지 않습니다.

**진행 (2026-11-18)**: 4장의 4번 묶음(C1·C3·W1·C5·C4)도 구현했습니다. 설계는 [loop-control-design.md](../design/loop-control-design.md)에 있습니다. C1은 모델 요약 없이 요청·도구 한 줄만 남기고, C4는 승인 대기 중에는 끼워 넣지 않으며 MCP 작업에는 없습니다.

**진행 (2026-11-18)**: 4장의 3번 묶음(C2·M1·S1·M2)도 구현했습니다. 설계는 [memory-skills-design.md](../design/memory-skills-design.md)에 있습니다. 기억은 파일 대신 DB에, 프로젝트 스킬은 `.pa/skills/` 대신 `.agents/skills/`에 두고, 대화 검색은 FULLTEXT 대신 낱말 부분 일치로 했습니다.

**진행 (2026-11-18)**: 4장의 2번 묶음(T1·T2·T4)도 구현했습니다. 설계는 [tool-results-design.md](../design/tool-results-design.md)에 있습니다. T2-b의 diff는 공백을 무시하고 맞췄을 때만 결과에 넣고, 구문 검사는 JSON(pa·서버)과 Python(pa)만 합니다.

**진행 (2026-11-18)**: 4장의 1번 묶음(A2·A1·A3)을 구현했습니다. 설계와 범위는 [approval-safety-design.md](../design/approval-safety-design.md)에 있습니다. A1은 셸 명령만 항상 허용하고(파일 쓰기는 내용이 매번 달라 제외), A2의 사용자 금지 목록(c)은 넣지 않았습니다.

항목 표기: `상`·`중`·`하`는 효과 대비 비용으로 매긴 우선순위입니다. 각 항목은 **참고**(그쪽이 하는 것) → **지금**(엠마) → **적용**(어떻게) → **비용** 순서입니다.

---

## 1. 한눈에 비교

| 영역 | 엠마 (2026-11-17) | Hermes Agent | OpenClaw |
|---|---|---|---|
| 루프 | AgentLoop, 단계 한도 10(웹·CLI)/20(MCP, 최대 50), 요청 10분 | 반복 예산 500(`agent.max_turns`), 길이는 압축으로 관리 | 모델 시도당 48시간(`agents.defaults.timeoutSeconds`), 길이는 압축으로 관리 |
| 컨텍스트 | ContextFitter: 60%를 넘으면 45%까지, 도구 결과 생략·오래된 대화 제거(요약 없음) | 50%에서 요약 압축, 앞 3·뒤 20개 메시지 보호 | 75%에서 요약 압축(최대 16,000자), 최근 20k 토큰 유지, 모델 없는 기록도 남김 |
| 도구 | file_*·ssh_exec(서버), file_search·shell_exec(pa) | 약 85개, 툴셋 단위로 켜고 끔 | 프로필(minimal/coding/messaging/full)+그룹(`group:fs` 등)+allow/deny 겹침 |
| 셸 | shell_exec 동기, 최대 20분, 결과 8,000자(앞·뒤) | `terminal(background=true)` → `process_manage`(poll/log/kill), 완료 알림 | `exec`가 `yieldMs`(10초) 뒤 핸들 반환 → `process`(poll/log/kill), 전체 출력은 파일 |
| 승인 | 위험 도구마다 승인, pa ask/auto, MCP `approve_commands`·`approve_paths`·읽기 전용 자동, `tool.check` 미리보기 | smart(보조 모델이 위험도 판정)/manual/off, 절대 금지 목록, once/session/always | deny/allowlist/ask/auto/full, 허용은 명령+폴더 단위로 영구 저장 |
| 위임 | worker_file·worker_server(`task` 문자열, 순차, 1단계) | `delegate_task(goal, context)`, `tasks[]` 병렬, `output_schema`, 깊이 1 | `sessions_spawn`(isolated/fork, 깊이 최대 5, 동시 8), 결과 announce |
| 기억 | 없음(대화 저장만) | MEMORY.md 2,200자·USER.md 1,375자 스냅샷, `memory` 도구, `session_search`(FTS5) | MEMORY.md+일별 메모, `memory_search`(벡터+키워드), 압축 전 flush, dreaming |
| 스킬 | 없음(호출자가 instruction에 매번 적음) | SKILL.md, `skills_list` → `skill_view` 점진 공개, 프로젝트 > 사용자 | SKILL.md, `<available_skills>` 압축 색인, `requires.bins/env`·`os` 조건 |
| 예약 | 없음 | cron(`jobs.json`), 새 세션, `[SILENT]`, 모델 없는 스크립트 작업 | automations, isolated/main 세션, owner 전달, idleOnly |
| 원격 PC | `pa host`(이름, caller/local 승인) | ssh·docker 백엔드 | nodes(기기 페어링, 노드 쪽 허용 목록) |
| 채널 | 웹·pa·MCP(Tailscale) | 25개 이상 메신저, DM 페어링 코드 | WhatsApp·Telegram·Slack 등, 게이트웨이 WebSocket |

구조는 셋이 같습니다(모델 호출 → 도구 실행 → 결과 전달 반복, 위험 작업 승인, 하위 에이전트, 원격 실행). 차이는 **길이 관리(압축 vs 단계 한도)**, **세션을 넘어가는 것(기억·스킬)**, **백그라운드(프로세스·예약)** 세 곳에 몰려 있습니다.

---

## 2. 적용 후보

### 2.1 셸·파일 도구

#### T1. 셸 출력 전체를 파일로 남기고 결과에는 끝부분과 경로만 `상`

- **참고**: OpenClaw `exec`는 게이트웨이에서 실행한 출력을 임시 파일(64MiB 상한)에 흘려 쓰고, 종료 알림에 종료 코드·시간·마지막 2,000자와 잘렸으면 `Full output: <경로>`를 붙입니다. Hermes `web_extract`는 15,000자 예산으로 앞·뒤를 주고 전체는 디스크에 저장하며, 백그라운드 프로세스 결과는 200,000자 꼬리를 64건·7일 보관합니다.
- **지금**: pa `shell_exec`·서버 `ssh_exec`는 결과 JSON 8,000자 안에 앞·뒤만 남기고 가운데를 버립니다. 버린 부분은 다시 실행하지 않으면 볼 수 없습니다. 긴 출력을 옮겨 적다 멈춘 문제(08 5.1-2)와 "출력은 파일로 저장하게 하고 성공/실패만"이라는 우회(08 1장)가 이 자리입니다.
- **적용**: pa가 출력을 `<작업 폴더>/.pa/out/<call_id>.log`(또는 OS 임시 폴더)에 쓰고 결과에 `output_file`과 "file_read(offset_line, limit_lines)로 볼 수 있음"을 넣습니다. 서버 `ssh_exec`는 `/workspace/.out/`. MCP `tool_calls[]`에도 경로를 넣습니다. 보관은 7일·64건(Hermes 값)으로 제한.
- **비용**: 작음(shell.js·SshExecTool 각 수십 줄). 출력 한도와 32k 컨텍스트를 건드리지 않고 긴 출력 문제를 품.

#### T2. file_edit 보강: 공백 허용 매칭, 결과에 diff, 읽지 않은 파일 덮어쓰기 거부, 구문 검사 `상`

- **참고**: Hermes `patch`는 정확 일치가 없으면 9단계 완화 전략(공백·들여쓰기 등)으로 찾고 통합 diff를 돌려주며, py/json/yaml/toml은 쓴 뒤 구문 검사를 합니다. `write_file`은 기존 파일이면 먼저 전체를 읽었어야 합니다. OpenClaw도 `edit`/`apply_patch`를 나누고 인자를 스키마로 검증한 뒤 실행합니다.
- **지금**: `file_edit`는 `old_str` 정확 1회 일치만. 실패하면 `EDIT_MATCH_ERROR`로 돌아가고 모델이 다시 읽습니다(단계 소모). 결과는 `{"replaced":1}`뿐입니다. `file_write`는 읽지 않은 기존 파일도 덮어씁니다(프롬프트로만 금지). 승인 전 `tool.check`는 diff·warnings를 만들지만 실행 결과에는 없습니다.
- **적용**:
  - (a) 정확 일치가 0개면 줄 끝 공백·들여쓰기 차이만 무시한 매칭을 시도하고 유일하면 적용, 결과에 `"matched":"whitespace"`로 표시. 여러 개면 지금처럼 오류.
  - (b) 결과에 적용된 통합 diff(이미 있는 `TextDiff`·`diff.js`)를 짧게 넣어 모델이 바뀐 줄을 보게 합니다.
  - (c) 같은 요청에서 `file_read`하지 않은 기존 파일에 `file_write`(append 아님)면 `NOT_READ` 오류로 돌려보냅니다(ToolContext·pa 세션에 읽은 경로 집합).
  - (d) `.json`은 쓴 뒤 파싱해 실패하면 `warning`(되돌리지 않음). `.py`는 호스트에 python이 있으면 `py_compile`.
- **비용**: 중간(files.js·FileEditTool·FileWriteTool, 테스트). 06 피드백 4.1의 지어낸 old_str·줄 누락이 가장 큰 비용이었고, (a)는 들여쓰기 오류(4.1-3)를, (c)는 "읽지 않고 쓰기"를 서버가 막습니다.

#### T3. 백그라운드 명령: 일정 시간 뒤 핸들 반환 + process 도구 + 종료 알림 `중`

- **참고**: OpenClaw `exec`는 `yieldMs`(기본 10초, 최대 120초) 안에 안 끝나면 `status: running`과 sessionId를 돌려주고, `process` 도구로 poll(최대 30초)·log(기본 마지막 200줄)·kill·write를 합니다. 끝나면 종료 코드와 마지막 2,000자를 모델에 알립니다(세션당 16개, 게이트웨이당 64개). Hermes는 `terminal(background=true)`로 시작하고 `process_manage`(list/poll/log/wait/kill/write)로 다루며, 조용한 프로세스를 두 번 이상 poll하면 완료 알림으로 자동 전환하고, 단순 명령 끝의 `&`는 자동 백그라운드, `nohup`·`disown` 형태는 거부합니다.
- **지금**: `shell_exec`는 끝날 때까지 기다립니다(기본 120초, `timeout_sec`로 20분). 긴 작업은 호출자가 `deploy.ps1 -Background` + 상태 확인 명령으로 우회합니다(06 5.3, 08). 백그라운드 작업 도구는 06 6.2와 09 7장에서 두 번 미뤘습니다(`commands` + `stop_when`으로 충분).
- **적용**(다시 올리는 이유): `commands`는 명령이 정해진 MCP 작업에만 맞고, 모델이 직접 빌드를 돌리는 웹·CLI 세션에는 여전히 동기 대기뿐입니다. OpenClaw 방식이 가볍습니다. `shell_exec`에 `yield_sec`(기본 없음 = 지금처럼 동기)를 더해 넘으면 `{"running":true,"process_id":…,"output_tail":…}`, pa에 `process` 도구(poll/log/kill) 하나. 끝나면 pa가 서버에 알리고 서버는 NOTICE 메시지로 대화에 넣습니다. 서버 `ssh_exec`는 제외(원격 프로세스 추적은 별도).
- **비용**: 중간(shell.js·process 도구·프로토콜 1개·서버 카탈로그). 모델이 poll을 반복해 단계를 태우지 않도록 poll에 최대 대기(30초)를 두고 프롬프트에 "끝 알림을 기다림"을 적습니다.

#### T4. file_read 결과에 다음 위치와 전체 줄 수 `하`

- **참고**: Hermes `read_file`은 `LINE|CONTENT` 형식에 offset/limit, 100K자에서 줄 경계로 자르고 `next_offset`을 돌려줍니다. 바이너리·10MB 초과는 거부합니다.
- **지금**: `offset_line`·`limit_lines`는 있지만 결과가 본문뿐입니다. 파일이 `max-read-bytes`를 넘으면 `FILE_TOO_LARGE`만 와서 모델이 범위를 추측합니다.
- **적용**: `FILE_TOO_LARGE` 대신 앞 N줄을 돌려주고 `{"total_lines":3120,"next_offset_line":201,"truncated":true}`를 붙입니다. 줄 번호 접두어(`12|`)는 `old_str`에 섞여 들어갈 위험이 있어 넣지 않습니다.
- **비용**: 작음.

#### T5. 도구 인자 스키마 검증 공통화 `하`

- **참고**: OpenClaw는 실행 전에 인자를 도구의 JSON 스키마로 검증합니다. Hermes는 registry에서 오류를 공통 형식으로 감쌉니다.
- **지금**: `ToolArgs`와 도구별 검사.
- **적용**: ToolDispatcher가 `required`·`type`·`enum`만 검사하는 작은 검증기(라이브러리 없이)로 `INVALID_ARGUMENTS` 메시지를 "어느 필드가 어떤 형식이어야 함"으로 통일합니다. 전체 JSON Schema 검증 라이브러리는 추가 결정이 필요합니다.
- **비용**: 작음~중간.

### 2.2 승인·정책

#### A1. "이 폴더에서 항상 허용" 영구 허용 목록 `상`

- **참고**: OpenClaw 승인 카드는 Allow Once / Always Allow Here / Don't Allow입니다. Always는 정확한 argv 해시와 작업 폴더에 묶인 항목을 SQLite에 저장하고(`source: allow-always`, `lastUsedAt`) 다음부터 묻지 않습니다. 승인은 설정을 더 엄격하게만 바꿀 수 있고 거부가 항상 이깁니다. Hermes는 CLI 답이 once/session/always/deny이고 always는 `config.yaml`의 `command_allowlist`에 쌓입니다.
- **지금**: pa는 `[y]/[n]/[a]`뿐이고 `[a]`는 그 뒤 모든 위험 도구를 자동 허가합니다(전부 아니면 전무). MCP는 작업마다 `approve_commands`(글자 그대로)·`approve_paths`. 08 피드백에서 사전 승인이 "가장 큰 개선"이었고, 같은 명령(빌드·배포)이 세션마다 반복됩니다.
- **적용**: pa 승인 질문에 `[w] 이 명령은 이 폴더에서 항상 허용`을 추가합니다. `~/.pa/approvals.json`에 `{workspace_key, tool, command(정확 일치) 또는 path_pattern, added_at, last_used}`로 저장하고, `tool.check` 단계에서 조회해 맞으면 `approval: "always-allow"`로 실행합니다. `pa host`도 같은 파일을 봅니다(caller 모드에서는 요청자 승인 대신 이 목록이 먼저). 관리: `pa approvals list|remove`. 완화는 금지: 서버 정책이 deny면 목록이 있어도 실행하지 않습니다(OpenClaw의 "tighten only").
- **비용**: 작음~중간(approval.js·check.js·config.js).

#### A2. 절대 금지 목록과 위험 패턴 경고 `상`

- **참고**: Hermes는 설정으로 끌 수 없는 hardline blocklist(`rm -rf /`, fork bomb, 루트 mkfs, 디스크 dd, Windows 드라이브 삭제, `Restart-Computer`/`Stop-Computer`, 루트에서 pipe-to-shell)와 그 위의 DANGEROUS_PATTERNS(`rm -r`, `chmod 777`, `DROP TABLE`, WHERE 없는 `DELETE`, `systemctl stop`, `pkill -9`, `curl | sh`, `docker rm/prune` 등)가 있고, 컨테이너 백엔드에서만 패턴 검사를 건너뜁니다. `approvals.deny`에 fnmatch 글롭을 더할 수 있고 YOLO보다 먼저 검사합니다. OpenClaw는 `tools.exec.strictInlineEval`(`python -c`, `node -e` 등 인라인 평가는 승인 필요)과 `safeBins`(stdin만 쓰는 안전 바이너리)가 있습니다.
- **지금**: pa는 `--auto`면 어떤 명령이든 실행합니다. `tool.check`의 warnings는 구문·없는 cmdlet·자리표시자뿐이고, 서버 `ssh_exec`도 패턴 검사가 없습니다.
- **적용**: check.js에
  - (a) `BLOCKED` 등급: 위 hardline 목록(bash·PowerShell 양쪽: 드라이브 루트의 `Remove-Item -Recurse`, `Format-Volume`, `Clear-Disk`, `rm -rf /`, `mkfs`, `dd of=/dev/`)은 ask/auto·`pre_approved`와 무관하게 거부하고 모델에 `BLOCKED`로 돌려줍니다.
  - (b) warnings에 위험 패턴(재귀 삭제, `git push --force`, `git reset --hard`, `docker … prune`, `curl … | sh`, 인라인 평가)을 더해 승인 카드와 MCP `pending_approval.warnings`에 보입니다.
  - (c) 선택: 사용자가 `.pa/deny` 글롭 목록을 둘 수 있게.
  - 서버 SshExecTool도 (a)(b)를 같은 목록으로.
- **비용**: 작음. `--auto`·`approve_read_only`·A1을 더 넓게 써도 되는 안전망.

#### A3. 승인 대기 시간을 요청 제한 시간에서 제외 `중`

- **참고**: OpenClaw는 도구 승인을 기다리는 동안 실행 예산(`timeoutSeconds`)을 멈춥니다.
- **지금**: 웹·CLI 요청은 `loop.request-timeout` 10분이 승인 대기(pa 로컬 승인 최대 5분)를 포함합니다(`AgentWebSocketHandler`의 `run.get(requestTimeout)`). 사람이 자리를 비우면 승인한 뒤 남은 시간이 거의 없습니다. MCP는 task-timeout 30분이 승인 대기 10분을 포함합니다.
- **적용**: 승인 하나가 끝날 때마다 마감을 그 대기 시간만큼 미룹니다(ApprovalService·ClientToolGateway가 대기 구간을 기록).
- **비용**: 작음.

#### A4. 정책 평가 순서를 한 곳에 명시 `하` (문서만)

- **참고**: OpenClaw는 도구 정책(allow/deny, deny 우선) → 샌드박스 → elevated → 승인(allowlist → ask → askFallback)의 순서를 한 페이지로 설명하고 `openclaw sandbox explain`으로 왜 막혔는지 보여 줍니다.
- **지금**: 엠마의 순서(서버 `approval-mode: deny` → `auto-approve-tools` → MCP `approve_*` → 읽기 전용 → `pre_approved` → 호스트 local/caller → pa ask/auto)가 설계서 여러 곳에 흩어져 있습니다.
- **적용**: 사용 가이드 8장 또는 상세 설계 14장에 평가 순서 표 하나. A1·A2를 넣으면 그 자리도 함께.

### 2.3 컨텍스트·루프

#### C1. 생략한 대화 자리에 모델 없는 기록, 첫 사용자 메시지 보호 `중`

- **참고**: OpenClaw 압축은 요약(최대 16,000자) 외에 모델 없이 만든 결정적 기록(최대 6,000자: 압축된 구간의 범위·도구 호출 등)을 덧붙이고, 도구 호출과 결과는 짝으로 유지합니다. Hermes는 앞 3개(`protect_first_n`)와 뒤 20개(`protect_last_n`) 메시지를 보호하고 하위 에이전트의 첫 메시지(작업 지시)는 압축에서 항상 남깁니다.
- **지금**: ContextFitter는 도구 결과를 "[이전 도구 결과 생략 (원래 N자)]"로 바꾸고 오래된 대화를 통째로 뺍니다. 뺀 대화는 흔적이 없어 "아까 고친 파일"을 모델이 모릅니다. 요약은 없습니다(22 tok/s라 긴 요약은 분 단위).
- **적용**:
  - (a) 오래된 대화를 뺄 때 한 줄 기록을 남깁니다: "[이전 대화 N개 생략: 11-10 12:00~12:30, 요청 '…', file_edit 3회(a.py, b.py)]". 토큰이 거의 없고 생성 비용이 0입니다.
  - (b) 현재 요청의 첫 USER 메시지(MCP instruction)는 어떤 단계에서도 자르지 않음을 테스트로 고정합니다.
  - (c) 선택: 생략 경계가 바뀔 때 한 번만 200토큰 이내 요약을 Gemma로 만들어 DB에 저장합니다(경계가 안정적이라 재사용됨). 요약 생성 시간(약 10초)을 받아들일지는 결정 사항.
- **비용**: (a)(b) 작음, (c) 중간.

#### C2. 시스템 프롬프트와 색인은 세션 시작 스냅샷으로 고정 `상` (설계 규칙)

- **참고**: Hermes는 MEMORY.md·USER.md·스킬 색인을 세션 시작 때 시스템 프롬프트에 얼려 넣고(프롬프트 캐시) 중간 변경은 다음 사용자 메시지에 메모로 붙입니다. OpenClaw도 스킬 스냅샷을 세션 시작에 찍고 파일 변화는 다음 세션에 반영합니다.
- **지금**: 시스템 프롬프트는 세션 유형별로 고정, 도구 순서 고정, ContextFitter가 생략 경계를 대화 단위로 유지. 같은 원칙을 이미 지킵니다.
- **적용**: M1(기억)·S1(스킬)을 넣을 때 "시스템 프롬프트는 세션 중 바뀌지 않는다, 바뀐 내용은 다음 USER 메시지 앞에 짧은 NOTICE로"를 규칙으로 둡니다. llama-server 프롬프트 캐시가 깨지지 않게 하기 위해서입니다.

#### C3. 재시작 때 대기 중(queued) MCP 작업은 이어 실행, run_task 멱등 키 `중`

- **참고**: OpenClaw는 정상 종료 때 실행 중인 세션마다 표시를 남기고 시작할 때 "현재 상태를 확인하라"는 시스템 입력 하나로 재개하며, 크래시면 저장된 run id로 한 번만 재개합니다. 부작용 있는 RPC(`send`, `agent`)는 멱등 키를 요구하고 짧은 중복 제거 캐시를 둡니다.
- **지금**: 서버 재시작(배포)이면 Redis의 queued·running 작업을 모두 `failed`/`INTERRUPTED`로 바꿉니다. queued는 아무것도 실행하지 않았는데도 실패합니다. MCP 클라이언트가 `run_task` 응답을 못 받고 재시도하면 같은 작업이 두 번 생깁니다.
- **적용**: (a) RecoveryRunner가 `queued` 작업은 실행기에 다시 넣고 `running`만 `INTERRUPTED`로. 실행 중이던 작업은 재개하지 않습니다(도구 부작용). (b) `run_task`에 선택 `idempotency_key`(또는 같은 `chat_id`·instruction 해시가 60초 안에 오면 기존 `task_id` 반환).
- **비용**: 작음.

#### C4. 실행 중 메시지 끼워 넣기(steer) `중`

- **참고**: Hermes `display.busy_input_mode`는 interrupt(기본)/queue/steer로, 실행 중에 입력하면 중단하거나 끝난 뒤 처리하거나 다음 모델 호출에 끼워 넣습니다. `/btw`는 흐름을 끊지 않는 질문입니다. OpenClaw `sessions_send`의 followup/notify/steer와 채널별 queue mode(steer/followup/collect/interrupt)도 같습니다.
- **지금**: 요청 중에 `chat.send`를 보내면 `BUSY`입니다. 방향을 바꾸려면 Ctrl+C로 취소하고 다시 보내야 하고, Gemma는 다시 시작하는 비용(프롬프트 처리+단계)이 큽니다.
- **적용**: pa·웹에서 실행 중 입력을 `chat.steer`로 보내면 서버가 다음 모델 호출 전에 USER 메시지로 끼워 넣습니다(현재 도구 호출은 끝까지). 승인 대기 중이면 거절+steer로 처리. queue(끝난 뒤 보내기)는 생략.
- **비용**: 중간(AgentLoop 끼워 넣기 지점, 프로토콜 1개, CLI 입력 처리).

#### C5. 작업 호스트·MCP 작업의 도구 집합을 설정·요청으로 고르기 `중`

- **참고**: Hermes는 툴셋(file, terminal, web, delegation 등)을 플랫폼별로 켜고 끄고(`hermes tools`, `--toolsets`), 하위 에이전트는 clarify·memory·send_message·cronjob이 막힙니다. OpenClaw는 프로필(minimal/coding/messaging/full)+그룹(`group:fs`, `group:runtime`)+allow/deny를 전역·제공자·발신자·에이전트별로 겹치고, 거부가 항상 이기며, 제거된 도구는 모델에 스키마조차 보내지 않습니다.
- **지금**: `SessionToolsResolver`가 클라이언트 유형(web/cli/mcp/host)별로 코드에서 정합니다. `pa host --read-only`가 유일한 조절이고 `run_task`는 도구를 고를 수 없습니다.
- **적용**: application.yml에 이름 붙인 집합(`agent.toolsets.read-only: [file_list, file_read, file_search]`, `files` 등)을 두고 `run_task`의 `toolset`(또는 `tools` 목록)으로 고릅니다. 호스트가 선언한 도구와 교집합, 서버 정책 거부 우선. 도구를 빼면 정의도 보내지 않으므로 32k에서 프롬프트도 줄어듭니다.
- **비용**: 작음~중간.

### 2.4 Worker(위임)

#### W1. worker 호출에 `context`를 분리하고 `tasks[]` 일괄 실행 `중`

- **참고**: Hermes `delegate_task`는 `goal`과 `context`를 따로 받고(자식은 부모 이력을 전혀 모르므로 부모가 명시적으로 넘김), `tasks[]`로 여러 작업을 한 번에(병렬, 최대 10) 보내며, 자식의 최종 요약만 부모에 돌아옵니다. `output_schema`를 주면 결과를 검증하고 한 번 교정 턴을 줍니다. OpenClaw `sessions_spawn`은 `context: isolated|fork`입니다.
- **지금**: worker_file·worker_server는 `task` 문자열 하나. 부모가 이미 읽은 파일 내용을 자식이 다시 읽고(단계 소모), 작업이 여러 개면 부모가 worker를 여러 번 부릅니다(부모 단계 소모).
- **적용**: (a) 인자에 `context`(부모가 읽은 내용·제약)를 더해 자식의 첫 USER 메시지를 `task + context`로 만듭니다. (b) `tasks[]`를 받으면 순차 실행(llama `--parallel 1`이라 병렬 이득 없음)하고 결과를 번호 붙여 합칩니다. 부모 모델 호출 1번으로 자식 N개. (c) 자식 보고 형식을 프롬프트로 고정("바꾼 파일 / 확인한 사실 / 못 한 것"). `output_schema`는 R2와 함께.
- **비용**: 작음.

### 2.5 기억

#### M1. 장기 기억: 글자 상한이 있는 MEMORY.md·USER.md 스냅샷과 memory 도구 `상`

- **참고**: Hermes는 `~/.hermes/memories/MEMORY.md`(2,200자, `memory.memory_char_limit`)와 `USER.md`(1,375자)를 세션 시작에 시스템 프롬프트로 얼려 넣고 사용량 머리글("67% — 1,474/2,200자")을 붙입니다. `memory` 도구는 add/patch/remove만(읽기 없음, replace 없음), 상한을 넘는 쓰기는 오류와 현재 항목을 돌려줘 모델이 한 번에 정리하게 하고, 중복은 조용히 건너뛰며, 항목은 주입·유출·보이지 않는 유니코드를 검사합니다. `memory.write_approval`로 쓰기를 보류하고 `/memory approve`로 승인할 수 있습니다. OpenClaw는 MEMORY.md+`memory/YYYY-MM-DD.md` 일별 메모, `memory_search`(벡터+키워드), 압축 직전 "memory flush" 턴, dreaming(승격)입니다.
- **지금**: 대화는 MySQL에 남지만 다음 대화에 아무것도 이어지지 않습니다. 사용자 선호(예: "일본어 번역은 히라가나만", "빌드는 deploy.ps1")가 프롬프트나 instruction에 매번 들어갑니다. 설계서 1.3에서 "장기 기억"은 범위 밖입니다.
- **적용**: Hermes 방식이 32k·단일 사용자에 맞습니다. `workspace/memory/MEMORY.md`(2,000자)·`USER.md`(1,000자)를 세션 시작에 main 프롬프트 뒤에 붙입니다(C2 규칙). `memory` 도구(add/patch/remove, target memory|user)는 `dangerous=true`로 승인을 받거나, 쓰기를 보류 파일에 두고 웹·pa에서 `/memory approve`. 상한 초과는 오류+현재 목록. 주입 검사는 간단히(URL·"ignore previous" 류·제어 문자). 검색·임베딩·일별 메모·dreaming은 넣지 않습니다(3장). 프롬프트에 "사용자가 선호·사실을 말하면 memory에 저장"을 한 줄. MCP 세션에도 같은 스냅샷.
- **비용**: 중간(도구 1개, 파일 2개, 프롬프트, 웹·CLI 승인 표시).

#### M2. 대화 검색 도구 `중`

- **참고**: Hermes `session_search`는 `state.db`의 FTS5로 지난 대화를 검색합니다(원문 반환, 요약 없음. README는 LLM 요약이라고 적어 문서가 어긋남). 모양은 discovery/scroll/read/browse. OpenClaw는 `sessions_search` → `sessions_history`.
- **지금**: MCP `list_chats`·`get_chat_history`(호출자용)와 `pa chats`뿐. 모델이 "지난주에 고친 그 설정 파일"을 찾을 길이 없습니다.
- **적용**: `chat_message.json_text`에 MySQL FULLTEXT(ngram 파서)를 걸고 `chat_search(query, limit)` 도구(결과: chat_id·날짜·맞은 메시지 앞 200자)와 읽기 도구(`get_chat_history`와 같은 것)를 모델에 줍니다. `pa chats --search`.
- **비용**: 작음~중간(Flyway 1개, 도구 2개).

### 2.6 스킬

#### S1. SKILL.md 스킬: 색인은 프롬프트에, 본문은 요청할 때 `상`

- **참고**: 둘 다 Markdown+YAML frontmatter입니다. Hermes는 `~/.hermes/skills/<분류>/<이름>/SKILL.md`, `skills_list()`(이름·설명·분류, 약 3k 토큰) → `skill_view(name[, path])`로 점진 공개, 색인은 시스템 프롬프트에 고정, 우선순위 프로젝트(`<repo>/.hermes/skills`) > 사용자 > 외부, 프로젝트 스킬은 `hermes skills trust`가 있어야 하고, `platforms: [windows]`로 OS 제한, `required_environment_variables`, `/<skill>` 슬래시 명령, 번들. OpenClaw는 `<available_skills>` 압축 XML 색인(스킬당 약 97자+이름·설명), `skills.limits.maxSkillsPromptChars`를 넘으면 설명부터 줄이고 넘친 스킬은 `skills_search`/`skills_read`로, `metadata.openclaw.requires.bins/env`·`os`로 조건부 노출, 우선순위 workspace > `~/.agents` > state > bundled, 세션 시작 스냅샷+파일 감시.
- **지금**: 반복 작업의 절차(ThirstSwap 배포: `deploy.ps1 -Background` → `-Status` → `DEPLOY_DONE`)를 호출자가 `run_task` instruction에 매번 적습니다. [emma_instruction.md](../feedback/emma_instruction.md)가 그런 지시문입니다.
- **적용**: 서버 `workspace/skills/<이름>/SKILL.md`, 작업 호스트는 `<프로젝트>/.pa/skills/`(`pa host` 등록 때 색인 전송, 프로젝트 > 서버). 색인(이름·설명 한 줄, 상한 1,500자)은 세션 시작에 시스템 프롬프트 끝에, `skill_view(name)` 도구로 본문. frontmatter는 `name`, `description`, `os`(darwin/linux/win32), `requires_bins`(호스트에 없으면 숨김). MCP `run_task(skill: "deploy")`는 본문을 instruction 앞에 붙입니다. 스킬 작성은 사람·호출자(git 등)만, 에이전트가 만드는 기능은 넣지 않습니다(3장).
- **비용**: 중간(색인·도구·호스트 프로토콜·프롬프트).

### 2.7 예약 작업·알림

#### J1. 예약 작업: `commands`형 작업을 시간표로, 결과는 알림으로 `중`

- **참고**: Hermes cron은 `~/.hermes/cron/jobs.json`, 60초 틱, 작업마다 새 에이전트 세션, `--no-agent --script`(모델 없이 스크립트만: stdout이 비면 조용, 0이 아니면 알림), `[SILENT]`로 전달 억제, `[CRON_FAILURE]`, 놓친 실행 따라잡기(`catch_up_missed`, `misfire_grace_minutes 10`), 실패 3회 알림, `approvals.cron_mode deny`(승인이 필요한 작업은 무인이면 거절). OpenClaw automations는 isolated/main 세션, `delivery.target owner`, `idleOnly`, `activeHours`, 작업별 scratch, `NO_REPLY`.
- **지금**: 예약 실행이 없습니다.
- **적용**: `agent.cron[]`(또는 MySQL 표) `{name, schedule(5필드), client?, commands|instruction, stop_when, deliver: chat_id}`. 실행은 McpTaskService 그대로(새 대화, `client_type=cron`), 승인이 필요하면 거절(`approval-mode deny` 적용). 결과는 NOTICE 저장+`chat.notice`. 처음은 `commands`형(모델 없음)만: 서버 백업 확인·디스크 점검(`ssh_exec`), `pa host`의 빌드. "`stop_when`이 맞고 exit 0이면 알림 생략"이 `[SILENT]`에 해당.
- **비용**: 중간. heartbeat(능동 점검)는 하지 않습니다(3장).

### 2.8 운영·CLI

#### O1. pa `/undo`와 `/usage` `중`

- **참고**: Hermes 채팅 명령에 `/undo`, `/rollback`, `/usage`, `/insights`, `/status`가 있고, OpenClaw는 `/context list|detail`로 프롬프트 구성을 보여 줍니다.
- **지금**: pa는 `/chats` `/resume` `/new` `/mode`. 잘못된 수정을 되돌리려면 사용자가 git으로 합니다. 토큰·시간·도구 횟수는 피드백 문서에서 손으로 셌습니다.
- **적용**: (a) pa가 승인된 `file_write`·`file_edit` 직전 사본을 `.pa/undo/<순번>`에 두고 `/undo`로 마지막 변경(또는 요청 단위)을 되돌립니다. (b) `/usage`: 이번 대화의 요청 수·모델 호출·도구 호출·소요 시간·추정 토큰(서버가 ModelProgress로 이미 세는 값)을 표로. 웹에도 같은 값.
- **비용**: 작음~중간.

#### O2. 점검 명령(doctor) `하`

- **참고**: `openclaw doctor --fix`(설정 이전·허용 목록 정리), `hermes config check`, `hermes memory status`, `openclaw sandbox explain`.
- **지금**: `pa check`(포트·토큰·Tailscale). 서버 쪽은 actuator health뿐.
- **적용**: `/api/doctor`(또는 actuator 상세)에 llama 응답·SSH 키 권한·known_hosts·workspace 쓰기·Redis·MySQL·디스크를 모아 `pa check --server`로 보여 줍니다.
- **비용**: 작음.

#### O3. 서버 쪽 셸(샌드박스 컨테이너) `중` (결정 필요)

- **참고**: Hermes `terminal.backend: docker`는 프로필당 영구 컨테이너 1개(세션·하위 에이전트 공유, `container_persistent`), CPU 1·메모리 5120MB·디스크 상한, 네트워크 on/off, env 전달 allowlist, capability drop·PID 256, 300초 유휴 회수입니다. 컨테이너 백엔드에서는 위험 패턴 검사를 건너뜁니다(컨테이너가 경계). OpenClaw는 `agents.defaults.sandbox.mode off|non-main|all`, `workspaceAccess none|ro|rw`.
- **지금**: 서버 작업 공간에는 셸이 없습니다. `pa host` 없는 MCP 작업과 웹 대화는 파일만 읽고 쓸 뿐 테스트·빌드를 못 돌립니다. `ssh_exec`는 등록된 원격 호스트만.
- **적용**: app 컨테이너와 `/workspace`를 공유하는 `sandbox` 서비스(네트워크 없음, 메모리 상한)에 `docker exec`로 `shell_exec`를 보내는 서버 도구. 위험 도구로 두되 A2 금지 목록만 적용. 이미지와 언어 런타임(python, node)은 결정 사항(새 이미지 추가).
- **비용**: 중간~큼(compose 서비스, 도구, 보안 검토).

#### O4. 환경 변수 전달 제한 `하`

- **참고**: Hermes `execute_code`는 이름에 KEY/TOKEN/SECRET/PASSWORD/CREDENTIAL/AUTH가 든 변수를 빼고, MCP 하위 프로세스에는 PATH·HOME·LANG 등 최소만 주며, `terminal.env_passthrough`로 더합니다. OpenClaw `exec`는 `env.PATH`·`LD_*`·`DYLD_*` 덮어쓰기를 거부합니다.
- **지금**: pa `shell_exec`는 `PA_TOKEN`만 빼고 사용자 환경 전체를 넘깁니다.
- **적용**: 위 이름 패턴을 기본으로 빼고 `pa host --env-passthrough GITHUB_TOKEN`으로 되살립니다. 빌드 도구가 토큰을 쓰는 경우가 있어 기본값은 결정 사항.
- **비용**: 작음.

#### R2. run_task `result_schema` `하`

- **참고**: Hermes `delegate_task`의 `output_schema`: 결과가 스키마에 안 맞으면 한 번 교정 턴을 줍니다.
- **지금**: 호출자(Claude)가 result 텍스트를 `tool_calls`와 대조합니다. `commands`형은 서버가 구조화 결과를 만듭니다.
- **적용**: `run_task`에 `result_schema`(필수 키 목록 정도)를 주면 마지막 답을 JSON으로 요구하고, 키가 빠지면 도구 없이 한 번 되묻고, 결과에 `result_json`을 넣습니다. 전체 JSON Schema 검증은 T5와 같은 결정.
- **비용**: 작음.

#### R3. 메신저 채널 `하`

- **참고**: 둘 다 Telegram·Discord·Slack 등 어댑터와 페어링이 있습니다.
- **지금**: Tailscale 안에서 웹(폰 브라우저 포함)·pa·MCP.
- **적용**: 필요하면 Telegram 봇 하나(메시지 → `chat.send`, 답 → 메시지, 승인은 인라인 버튼). 단일 사용자라 페어링·허용 목록은 토큰 하나로 충분. 웹이 폰에서 이미 되므로 낮음.

---

## 3. 보고 적용하지 않기로 한 것

| 항목 | 출처 | 이유 |
|---|---|---|
| 보조 모델의 위험도 판정(smart approvals) | Hermes `approvals.mode: smart` | 모델이 Gemma 하나(슬롯 1개)라 판정 호출이 본 작업을 막고 느림. 06 피드백의 분석 신뢰도로 보아 판정도 믿기 어려움. 패턴 목록(A2)으로 대신 |
| 벡터 검색 기억·임베딩 | OpenClaw `memory_search` | 임베딩 모델·인덱스 추가. 단일 사용자 분량은 MySQL FULLTEXT(M2)로 충분 |
| 압축 전 memory flush, 백그라운드 자기 개선 리뷰, dreaming | OpenClaw, Hermes `auxiliary.background_review` | 턴마다 추가 모델 호출. 슬롯 1개를 점유해 사용자의 다음 요청이 기다림 |
| 긴 요약 압축(16,000자) | OpenClaw `maxSummaryChars` | 22 tok/s로 4k 토큰 요약은 3분. C1(a)의 모델 없는 기록과 짧은 요약으로 대신 |
| 반복 예산 500·48시간 | Hermes `max_turns`, OpenClaw `timeoutSeconds` | Gemma가 읽기를 반복하는 특성(06 6.2)상 단계 한도가 보호 장치. 유지 |
| 하위 에이전트 병렬·fork 컨텍스트·깊이 5 | Hermes `tasks[]` 병렬, OpenClaw `context: fork`, `maxSpawnDepth 5` | llama `--parallel 1`이라 병렬 이득 없음, 32k에서 부모 이력 복제는 낭비. 순차 `tasks[]`(W1)와 깊이 1 유지 |
| 에이전트가 스킬을 만들고 고침, Curator | Hermes `skill_manage`, `/learn`, curator | 지어내는 문제가 남아 있어 절차 문서는 사람·호출자가 씀. 쓰기 승인 체계도 그러면 불필요 |
| heartbeat·능동 점검 | OpenClaw "Proactive check" 30분 | GPU·슬롯을 주기적으로 점유. 필요한 점검은 J1의 `commands`형 예약으로 |
| 사용자 페어링·발신자별 정책·다중 에이전트 라우팅·프로필 | 둘 다 | 단일 사용자, 토큰 1개, Tailscale |
| 샌드박스/정책/elevated 3층 | OpenClaw | `pa host`의 caller/local과 서버 정책으로 같은 효과. 순서만 문서화(A4) |
| 도구 85개·대형 카탈로그 모드(`tool_search`) | Hermes, OpenClaw | 엠마 도구는 20개 안팎. 세션별 집합(C5)으로 줄이는 쪽이 맞음 |
| 모델 폴백 체인(429/5xx → 다른 제공자) | 둘 다 | 모델 서버 하나. ModelRouter 재시도 유지 |
| 장치 명령(camera, screen), 브라우저 도구 | OpenClaw nodes, Hermes `browser_*` | 코딩 에이전트 범위 밖 |

---

## 4. 제안 순서

효과와 비용으로 묶었습니다. 묶음마다 따로 결정할 수 있습니다.

1. **안전망과 승인**: A2 금지 목록·경고 → A1 영구 허용 → A3. 작고, 운영 중 가장 자주 닿는 곳. (2026-11-18 구현)
2. **도구 결과**: T1 출력 파일 → T2 file_edit 보강 → T4. 06·08 피드백에 남은 문제. (2026-11-18 구현)
3. **기억·스킬**: C2 규칙 → M1 → S1 → M2. 두 플랫폼과의 가장 큰 기능 차이. (2026-11-18 구현)
4. **루프**: C1 → C3 → W1 → C5 → C4. (2026-11-18 구현)
5. **백그라운드·예약**: T3 → J1. 두 번 미룬 것. 웹·CLI에서 모델이 직접 빌드를 돌리게 되면 필요. (2026-11-18 구현)
6. **결정이 필요한 것**: O3 서버 샌드박스, O4 환경 변수, T5·R2 스키마 검증 라이브러리, R3 메신저.

---

## 5. 출처와 주의

Hermes Agent (Nous Research)
- https://github.com/NousResearch/hermes-agent
- https://hermes-agent.nousresearch.com/docs/developer-guide/architecture
- https://hermes-agent.nousresearch.com/docs/developer-guide/context-compression-and-caching
- https://hermes-agent.nousresearch.com/docs/user-guide/features/delegation · memory · skills · tools · cron
- https://hermes-agent.nousresearch.com/docs/user-guide/security · configuration · messaging
- https://hermes-agent.nousresearch.com/docs/reference/tools-reference

OpenClaw
- https://github.com/openclaw/openclaw
- https://docs.openclaw.ai/concepts/agent-loop · architecture · session · compaction · memory · multi-agent
- https://docs.openclaw.ai/tools · tools/exec · tools/exec-approvals · tools/skills · tools/subagents(+ nesting, tool-reference)
- https://docs.openclaw.ai/gateway/sandbox-vs-tool-policy-vs-elevated · gateway/heartbeat
- https://docs.openclaw.ai/nodes(+ pairing-and-status, node-exec)
- https://docs.openclaw.ai/automation/cron-jobs

문서끼리 어긋난 값(수치는 참고로만 씀):
- Hermes 하위 에이전트 반복 기본값(250 또는 50), 터미널 백엔드 수(6 또는 7), `session_search`의 요약 여부(README는 LLM 요약, 기능 문서는 원문 반환).
- OpenClaw `exec` 기본 승인(한 페이지는 묻지 않음, 다른 페이지는 sandbox deny·on-miss ask). heartbeat 페이지는 이제 automations로의 이전 안내.
- 읽지 않은 페이지: Hermes Curator·Prompt Assembly, OpenClaw `exec-approvals-advanced`(읽기 전용 판정 세부), cron 하위 페이지(schedules·delivery), `concepts/queue`.
