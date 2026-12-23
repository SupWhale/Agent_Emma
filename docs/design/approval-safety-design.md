# 승인 안전장치 상세 설계서 (구현용): 금지 명령, 항상 허용, 승인 대기 시간

> [agent-platform-ideas.md](../research/agent-platform-ideas.md)의 제안 순서 1번(A2 → A1 → A3)을 구현하기 위한 설계입니다.
>
> **구현 상태 (2026-11-18)**: 전부 구현. 서버 테스트 359개, CLI 테스트 118개 통과(CLI의 Windows 전용 3개는 macOS에서 건너뜀). 실제 Gemma와 Windows PC로는 확인하지 않았습니다. 구현하며 정한 것은 `IMPLEMENTATION_NOTES.md`의 "승인 안전장치".
> 기존 상세 설계서 0장(구현 에이전트 지침)을 그대로 적용하고, 결정 사항은 `docs/architecture/IMPLEMENTATION_NOTES.md`에 기록합니다.
> 이 문서에 없는 프로토콜·도구 동작은 [cli-local-agent-design.md](cli-local-agent-design.md), [mcp-host-design.md](mcp-host-design.md), [chat-history-mcp-design.md](chat-history-mcp-design.md)를 따릅니다.

## 1. 개요

### 1.1 배경

| 문제 | 근거 |
|---|---|
| `pa --auto`, `[a]`, MCP 자동 승인(`approve_read_only`, `auto-approve-tools`)이면 어떤 명령이든 실행됩니다. 되돌릴 수 없는 명령을 막는 장치가 없습니다 | `approval.js`, `McpApprovalGateway` |
| 승인 카드와 MCP `pending_approval.warnings`에는 구문·없는 명령·자리표시자 경고만 있고, 재귀 삭제·강제 푸시 같은 위험은 표시되지 않습니다 | `check.js` |
| `pa`의 승인은 매번 묻기(`[y]`) 아니면 그 뒤 전부 자동(`[a]`)뿐입니다. 빌드·배포처럼 같은 명령을 대화마다 다시 승인합니다 | 08 피드백 1장("사전 승인이 가장 큰 개선") |
| 웹·CLI 요청의 10분 제한 시간, MCP 작업의 30분, worker의 3·5분에 승인을 기다린 시간이 들어갑니다. 사람이 자리를 비웠다 승인하면 남은 시간이 없어 바로 시간 초과가 납니다 | `AgentWebSocketHandler.runRequest`, `McpTaskService.outcome`, `WorkerService.delegate` |

### 1.2 목표

| 항목 | 목표 | 완료 기준 |
|---|---|---|
| A2 금지 명령 | 되돌릴 수 없는 명령은 승인 방식과 상관없이 실행하지 않음 | `rm -rf /`, `Format-Volume` 등이 `--auto`·`pre_approved`·MCP 자동 승인에서도 `BLOCKED` |
| A2 위험 경고 | 위험한 명령을 승인 카드·MCP 승인 요청·웹 승인 창에 표시 | `git push --force` 등에 경고 문장 |
| A1 항상 허용 | 같은 폴더의 같은 명령은 한 번 허용하면 다시 묻지 않음 | `[w]`로 저장, 다음 실행은 묻지 않음. `pa host`(caller)에서는 서버가 요청자 승인 없이 실행 |
| A3 승인 대기 시간 | 승인을 기다린 시간은 제한 시간에 넣지 않음 | 승인 대기 중에는 요청·작업·worker 시계가 멈춤 |

### 1.3 범위 외

- 파일 쓰기(`file_write`·`file_edit`)의 항상 허용: 같은 경로라도 내용이 매번 다르고, 승인의 가치가 diff 검토에 있기 때문입니다. 작업 하나 안에서는 MCP `approve_paths`가 그대로 있습니다.
- `ssh_exec`의 항상 허용: 웹에서도 승인하므로 PC의 목록이 맞지 않습니다.
- 셸 명령의 실제 효과 분석: 판정은 명령 글자만 봅니다. 스크립트 안의 명령, 변수 값, 별칭은 보지 않습니다.
- 사용자가 금지 목록을 더하는 설정(아이디어 문서 A2-c): 선택 항목이라 넣지 않았습니다.

---

## 2. 주요 결정

| 항목 | 결정 | 이유 |
|---|---|---|
| 판정 위치 | `shell_exec`는 `pa`(CLI), `ssh_exec`는 서버 | 실제로 실행하는 쪽이 마지막 관문. 이전 서버와 함께 써도 `pa`가 막음 |
| 판정 방식 | 따옴표·연결 기호를 해석해 명령 단위로 나눈 뒤 명령 이름과 인자로 판정 | 글자 검색만 하면 `grep "rm -rf /"`처럼 문자열을 찾는 명령도 막힘 |
| 금지(`BLOCKED`) 범위 | 아주 좁게: 루트·홈·최상위 시스템 폴더 재귀 삭제, 포맷·파티션 삭제, 디스크 장치에 직접 쓰기, 포크 폭탄 | 해제할 방법이 없으므로 정상 작업이 걸리면 안 됨. 나머지는 경고 |
| `BLOCKED` 뒤 루프 | `REJECTED`와 같이 남은 호출은 `SKIPPED`, 도구 없이 보고하고 끝냄 | 모델이 `find / -delete` 같은 다른 명령으로 우회하는 것을 막음 |
| 경고 | 실행은 막지 않고 승인 화면에 보여 줌. 자동 승인 판단은 바꾸지 않음 | 정상 작업에도 흔한 명령(`rm -r build`)이라 막으면 불편. 사람이 보는 정보로만 씀 |
| 판정 구현 | JS(`pa`, POSIX·PowerShell·cmd)와 Java(서버, POSIX)에 각각. 같은 사례 파일로 두 쪽 결과가 같은지 테스트 | 서버와 CLI는 언어가 달라 코드를 나눠 쓸 수 없음 |
| 항상 허용 저장 위치 | `pa` 설정 폴더의 `approvals.json` (PC별) | 승인 주체가 PC 앞의 사람. 서버에 두면 서버를 믿어야 함 |
| 항상 허용 범위 | 작업 폴더 키 + `shell_exec` + 명령 글자 그대로(앞뒤 공백 무시) | 패턴을 허용하면 다른 명령이 섞여 들어올 수 있음 |
| 경고가 있는 명령의 항상 허용 | 허용함. 저장할 때 경고를 보여 줌 | 글자 그대로 같은 명령이고 같은 폴더라 효과가 같음. 사람이 이미 경고를 봄 |
| `pa host` caller에서의 항상 허용 | `tool.check` 결과에 `always_allowed: true`. 서버가 요청자 승인 대신 자동 승인(`tool_calls[].approval`에 사유) | caller 모드는 PC에서 묻지 않으므로 `[w]`가 없음. 목록은 `pa approvals add`로 넣음 |
| 서버 정책과의 순서 | 서버 `approval-mode: deny`가 먼저. 목록은 정책을 넓히지 않음 | 서버 소유자의 전역 정책이 우선 |
| 승인 대기 시간 | 제한 시간마다 시계를 두고, 승인을 기다리는 동안 그 세션의 시계를 모두 멈춤 | 마감을 늘리는 것보다 정확하고, worker 안의 승인도 같은 방식으로 처리 |
| `pa`의 로컬 승인 | `pa`가 질문을 띄울 때·답을 받았을 때 `tool.approval_state`로 알림. 서버가 지원한다고 알린 경우에만 보냄 | 서버는 `tool.execute`를 보낸 뒤 승인과 실행을 구분할 수 없음. 이전 서버는 모르는 type을 오류로 처리함 |

---

## 3. 금지 명령과 위험 경고 (A2)

### 3.1 판정 결과

`assessCommand(command, shell)` (CLI), `CommandRisk.assessPosix(command)` (서버) → `{ blocked: 이유 | null, warnings: 문장[] }`.

- 명령 나누기: `;`, `&`, `&&`, `|`, `||`, 줄바꿈, 괄호, `{ }`, `$( )`·백틱으로 나눕니다. 큰따옴표 안의 `$( )`는 따로 판정합니다. 작은따옴표·큰따옴표 안의 글자는 한 단어입니다. `#` 주석과 heredoc 본문(`<<EOF … EOF`)은 명령으로 보지 않습니다.
- 앞의 변수 대입(`A=1 cmd`)과 감싸는 명령(`sudo`, `doas`, `env`, `nohup`, `nice`, `time`, `command`, `exec`, `timeout`)은 건너뛰고 실제 명령을 봅니다. `sudo`·`doas`는 경고를 더합니다.
- `sh|bash|zsh|dash|ksh -c "…"`, `eval …`, `pwsh|powershell -Command "…"`, `cmd /c …`는 안의 명령을 다시 판정합니다(3단계까지). `-EncodedCommand`는 경고만 합니다.
- 경고는 같은 문장을 한 번만, 나온 순서대로 넣습니다.

### 3.2 금지 (`BLOCKED`)

| 이유 (그대로 표시) | POSIX | PowerShell·cmd |
|---|---|---|
| 루트·홈·시스템 폴더를 통째로 지우는 명령 | `rm`의 재귀 옵션(`-r`, `-R`, `--recursive`) + 대상이 `/`, `/*`, `~`, `$HOME`, 최상위 시스템 폴더(`/usr`, `/etc`, `/home`, `/Users` 등), 홈 폴더(`/home/<이름>`, `/Users/<이름>`). `--no-preserve-root`. 시작 경로가 이런 곳인 `find … -delete` | `Remove-Item`(별칭 `rm`·`del`·`erase`·`rd`·`rmdir`·`ri`)의 `-Recurse`, `rd`·`rmdir`의 `/s` + 대상이 드라이브 루트(`C:\`), `~`, `$HOME`, `$env:USERPROFILE`·`SystemDrive`·`windir`·`ProgramFiles` 등과 cmd의 `%USERPROFILE%` 등, `C:\Windows`, `C:\Users`, `C:\Users\<이름>`, `C:\Program Files` |
| 디스크·파일 시스템을 지우거나 포맷하는 명령 | `mkfs`, `mkfs.*`, `mke2fs`, `wipefs`, `newfs*`, `diskutil erase*·partitionDisk·zeroDisk·randomDisk·secureErase` | `Format-Volume`, `Clear-Disk`, `Initialize-Disk`, `Remove-Partition`, `diskpart`, `format <드라이브>:` |
| 디스크 장치에 직접 쓰는 명령 | `dd of=/dev/sd*` 등, `> /dev/sd*`, `shred /dev/sd*` (`/dev/null` 등은 해당 없음) | 없음 |
| 포크 폭탄(프로세스를 끝없이 만드는 명령) | `:(){ :\|:& };:` 꼴 | 없음 |

대상 비교 전에 끝의 `/`, `/*`, `/.`(Windows는 `\`, `\*`)를 떼고, Windows 경로는 대소문자를 가리지 않습니다. `/tmp`는 시스템 폴더로 보지 않습니다.

결과(모델에 전달, CLI·서버 같음):

```json
{"error":"BLOCKED","message":"절대 실행하지 않는 명령입니다: 루트·홈·시스템 폴더를 통째로 지우는 명령. 실행하지 않았습니다(변경 없음). 같은 목적의 작업을 다른 명령이나 도구로 다시 시도하지 말고, 필요하면 사용자가 직접 실행해야 한다고 알리세요"}
```

### 3.3 경고

| 경고 (그대로 표시, `<>`는 채움) | 조건 |
|---|---|
| `관리자 권한으로 실행합니다(<sudo·doas·RunAs>)` | `sudo`, `doas`, `Start-Process -Verb RunAs` |
| `재귀 삭제(<rm -r·Remove-Item -Recurse·rd /s·del /s>): <대상 3개까지>` | 재귀 삭제 (금지 대상이 아닐 때) |
| `find -delete: 찾은 파일을 지웁니다` | `find … -delete` |
| `git push --force: 원격 저장소의 기록을 덮어씁니다` | `git push`의 `--force`, `-f`, `--force-with-lease`, `+` 참조 |
| `git reset --hard: 커밋하지 않은 변경을 버립니다` | |
| `git clean -f: 추적하지 않는 파일을 지웁니다` | `git clean`의 `-f`가 든 옵션, `--force` |
| `docker prune: 쓰지 않는 컨테이너·이미지·볼륨을 지웁니다` | `docker`·`podman` 명령에 `prune` |
| `docker volume rm: 볼륨(데이터)을 지웁니다` | |
| `compose down -v: 볼륨(데이터)까지 지웁니다` | `docker compose down`·`docker-compose down`의 `-v`·`--volumes` |
| `내려받은 스크립트를 바로 실행합니다(<curl> \| <sh>)` | `curl`·`wget` 출력이 셸·인터프리터로 파이프. PowerShell은 `iwr`·`irm`·`Invoke-WebRequest`·`Invoke-RestMethod`가 있는 명령의 `iex` |
| `인라인 코드 실행(<python3 -c>): 코드 내용은 검사하지 않습니다` | `python* -c`, `node -e·--eval·-p·--print`, `ruby -e`, `perl -e·-E`, `php -r`, `osascript -e` |
| `eval: 만든 문자열을 명령으로 실행합니다` / `Invoke-Expression: …` | `eval`, `Invoke-Expression`·`iex` |
| `인코딩된 명령(-EncodedCommand): 내용을 검사하지 못합니다` | `pwsh`·`powershell`의 `-EncodedCommand`·`-enc`·`-ec`·`-e` |
| `시스템 종료·재시작(<명령>)` | `shutdown`, `reboot`, `halt`, `poweroff`, `systemctl reboot·poweroff·halt`, `init 0·6`, `Restart-Computer`, `Stop-Computer` |
| `서비스 중지(<명령>)` | `systemctl stop·disable·mask`, `service <이름> stop`, `Stop-Service`, `net stop`, `sc stop` |
| `프로세스 강제 종료(<명령>)` | `kill -9·-KILL·-s KILL`, `pkill`, `killall`, `Stop-Process`, `taskkill /f` |
| `모든 사용자에게 쓰기 권한을 줍니다(chmod 777)` | `chmod`의 `777`·`666`·`a+w`·`o+w` |
| `SQL 데이터 삭제(<DROP TABLE·DROP DATABASE·TRUNCATE·DELETE FROM … WHERE 없음>)` | 명령 글자 전체에서 찾음 (`mysql -e "…"`, heredoc 포함) |

### 3.4 적용 지점

| 지점 | 금지 | 경고 |
|---|---|---|
| `pa`의 `tool.execute`(`shell_exec`) | 승인 방식(`ask`·`auto`·항상 허용·`pre_approved`)과 상관없이 실행 전에 `BLOCKED` | 승인 미리보기에 `⚠` 줄 |
| `pa host`의 `tool.check`(`shell_exec`) | `error: BLOCKED` → 서버는 요청자에게 묻지 않고 모델에 돌려줌 | `result.warnings` 앞쪽에 → MCP `pending_approval.warnings` |
| 서버 `ssh_exec` | `preview`에서 `BLOCKED`(승인 전), `execute`에서도 다시 확인 | `preview.warnings` → MCP `pending_approval.warnings`, 웹·`pa`의 `tool.approval_request.warnings` |
| `AgentLoop` | `BLOCKED`를 `REJECTED`처럼 처리 (2장) | |
| 시스템 프롬프트 | "error가 REJECTED가 아니면 다른 방법을 시도할 수 있다"를 `REJECTED·BLOCKED`로 (`main-*`, `worker-server`) | |
| MCP `run_task` 설명 | 금지 명령은 `BLOCKED`, PC의 항상 허용 명령은 승인 없이 실행됨을 한 줄씩 | |
| 웹 승인 창 | | `tool.approval_request.warnings`가 있으면 목록으로 표시 |

---

## 4. 항상 허용 (A1)

### 4.1 저장 파일

`<설정 폴더>/approvals.json` (`config.json`과 같은 폴더: Windows `%APPDATA%\personal-agent`, 그 밖 `~/.config/personal-agent`). POSIX는 권한 600. 임시 파일에 쓴 뒤 이름을 바꿉니다.

```json
{"version": 1, "rules": [
  {"workspace_key": "0123456789abcdef", "root": "/Users/me/proj", "tool": "shell_exec",
   "command": "npm test", "added_at": "2026-11-18T03:00:00.000Z"}
]}
```

- 찾을 때마다 파일을 다시 읽습니다(`pa`와 `pa host`가 같은 파일을 씀). 읽을 수 없거나 형식이 틀리면 빈 목록으로 보고 덮어쓰지 않습니다(추가는 실패로 알림).
- 비교: `workspace_key`와 `tool`이 같고, `command.trim()`이 글자 그대로 같을 때.

### 4.2 승인 흐름 (`Approver.approve`)

1. 미리보기 출력
2. 항상 허용 목록에 있으면 `(항상 허용: 이 폴더)` 표시 후 승인 — 비대화형(`pa -p`)에서도
3. `auto`면 승인
4. 비대화형이면 거절
5. 질문: `승인할까요? [y] 승인 / [n] 거절 / [w] 이 폴더에서 이 명령 항상 승인 / [a] 지금부터 자동 허가 › ` (`[w]`는 `shell_exec`일 때만)
6. `w`: 목록에 넣고 승인. 저장하지 못하면 알리고 이번만 승인

### 4.3 `pa host`

| 승인 방식 | 동작 |
|---|---|
| `local` | 4.2와 같음 |
| `caller` | `tool.check`에서 목록에 있으면 `result.always_allowed: true`. 서버는 `approval-mode: deny`가 아니면 요청자에게 묻지 않고 `pre_approved`로 보냄(`tool_calls[].approval`: `PC의 항상 허용 목록(이 폴더)`). `pa`는 `pre_approved` 없이 온 위험 작업은 지금처럼 거절 |

### 4.4 명령 `pa approvals`

| 명령 | 동작 |
|---|---|
| `pa approvals` | 이 폴더의 목록 (번호, 명령, 추가한 날) |
| `pa approvals --all` | 모든 폴더 (폴더별) |
| `pa approvals add "<명령>"` | 이 폴더에 넣음. 금지 명령이면 거절, 경고가 있으면 경고를 보여 주고 넣음. 이미 있으면 그대로 |
| `pa approvals remove <번호>` | 이 폴더 목록의 그 번호를 뺌 |

서버 연결·로그인이 필요 없습니다. `--root`, `--shell`(경고 판정의 셸)을 따릅니다.

### 4.5 한계 (사용 가이드에 적음)

허용한 명령이 실행하는 파일(`package.json`의 스크립트, `deploy.ps1`)이 바뀌면 바뀐 내용으로 실행됩니다. 엠마가 그런 파일을 고치는 승인 요청은 diff를 확인합니다.

---

## 5. 승인 대기 시간 제외 (A3)

### 5.1 시계

- `RequestClock`: 예산, 시작 시각, 멈춘 시간 합계, 멈춤 깊이. `pause()`·`resume()`은 겹쳐 불러도 됩니다(깊이). 멈춘 동안에는 남은 시간이 줄지 않습니다.
- `RequestClocks` (빈): 세션 ID별 시계 목록.
  - `await(sessionId, budget, future)`: 시계를 만들어 목록에 넣고, 멈춰 있지 않을 때만 남은 시간을 재며 결과를 기다립니다. 다 쓰면 `TimeoutException`. 끝나면 목록에서 뺍니다.
  - `pause(sessionId)`·`resume(sessionId)`: 그 세션의 시계를 **모두** 멈춥니다(요청 시계와 그 안의 worker 시계).
  - `paused(sessionId, supplier)`: 멈춘 채 실행.

| 제한 시간 | 세션 ID | 바뀌는 곳 |
|---|---|---|
| 웹·CLI 요청 `loop.request-timeout` | WebSocket 세션 | `AgentWebSocketHandler.runRequest` |
| MCP 작업 `mcp.task-timeout` | `mcp-<task_id>` | `McpTaskService.outcome` |
| worker `workers.*.timeout` | 위 세션 | `WorkerService.delegate` |

### 5.2 멈추는 때

| 승인 | 멈춤 |
|---|---|
| 서버 위험 도구(`ssh_exec`, 웹의 파일 도구) 승인, MCP 요청자 승인 | `ToolDispatcher`가 승인을 기다리는 동안 |
| `pa host` caller의 요청자 승인 | `ToolDispatcher`가 승인을 기다리는 동안 |
| `pa`·`pa host local`의 로컬 승인 | `pa`가 보낸 `tool.approval_state`의 `asking: true`부터 `false`까지. 실행이 끝나거나 연결이 끊기면 풀림 |

도구 실행 자체의 제한 시간(`client-tools.*`, `tools.*.timeout`)과 승인 대기 한도(`approval.timeout`, `client-tools.approval-timeout`, `mcp.approval-timeout`)는 그대로입니다.

---

## 6. 프로토콜 (protocol 2에 추가, 하위 호환)

| 방향 | 메시지 | 추가 |
|---|---|---|
| 서버 → 클라이언트 | `session.started`, `host.registered` | `features`에 `tool.approval_state` (`host.registered`에는 `features` 필드를 새로 둠) |
| 클라이언트 → 서버 | `tool.approval_state` (새 type) | `execution_id`, `asking`(boolean). 서버가 `tool.approval_state`를 알릴 때만 보냄. 이 연결의 실행 중인 `tool.execute`가 아니면 무시 |
| 클라이언트 → 서버 | `tool.check_result` | `result.always_allowed`(boolean, 선택) |
| 서버 → 클라이언트 | `tool.approval_request` | `warnings`(문장 목록, 없으면 빈 목록) |
| 도구 오류 | `BLOCKED` | 3.2 |

이전 버전과 섞였을 때: 이전 `pa`는 `tool.approval_state`·`always_allowed`를 보내지 않으므로 지금처럼 동작합니다(로컬 승인 시간이 제한 시간에 들어감). 이전 서버는 `always_allowed`·`warnings`를 무시하고, 새 `pa`는 `tool.approval_state`를 보내지 않습니다. 금지 판정은 `pa`가 하므로 이전 서버와도 동작합니다.

---

## 7. 테스트

### 7.1 CLI (`node --test`)

| ID | 내용 |
|---|---|
| R1 | 금지: POSIX(`rm -rf /`, `sudo rm -rf ~`, `rm -rf /usr/`, `rm -r --no-preserve-root x`, `bash -c 'rm -rf /'`, `echo "$(rm -rf /)"`, `dd of=/dev/sda`, `> /dev/sda`, `mkfs.ext4 /dev/sdb1`, 포크 폭탄), PowerShell(`Remove-Item -Recurse -Force C:\`, `rm -r $env:USERPROFILE`, `Format-Volume`, `cmd /c rd /s /q C:\`) |
| R2 | 금지 아님: `grep "rm -rf /" a`, `echo 'rm -rf /'`, `rm -rf build`, `rm -rf /tmp/x`, `rm -rf ./dist/*`, `dd if=/dev/zero of=/dev/null`, heredoc 본문의 `rm -rf /`, `# rm -rf /` 주석 |
| R3 | 경고 문장: 3.3 표의 조건별 |
| R4 | 사례 파일(`cli/test/fixtures/command-risk.json`)의 POSIX 사례 결과가 파일과 같음 (서버 테스트와 공유) |
| R5 | `pa`(ask·auto·`pre_approved`)에서 금지 명령은 묻지 않고 `BLOCKED`, 실행 안 됨 |
| R6 | `tool.check`: 금지면 `error.code: BLOCKED`, 경고는 `warnings`에 |
| R7 | 승인 미리보기에 `⚠` 경고 줄 |
| L1 | `[w]`: 목록에 넣고 승인, 다음 같은 명령은 묻지 않음, 다른 명령·다른 폴더는 물음 |
| L2 | 비대화형(`pa -p`)에서 목록에 있는 명령은 승인, 없는 명령은 거절 |
| L3 | 파일이 깨져 있으면 빈 목록, 추가 실패를 알리고 이번만 승인 |
| L4 | `tool.check`에 `always_allowed: true` (목록에 있을 때만) |
| L5 | `pa approvals` 목록·추가(금지 거절, 경고 표시)·삭제 |
| W1 | 서버가 `tool.approval_state`를 알리면 질문 전후로 `asking: true`·`false`를 보내고, 알리지 않으면 보내지 않음. 자동 승인·항상 허용이면 보내지 않음 |

### 7.2 서버 (JUnit, Testcontainers)

| ID | 내용 |
|---|---|
| S1 | `CommandRisk`가 사례 파일의 POSIX 사례와 같은 결과 |
| S2 | `ssh_exec` 금지 명령: 승인 요청 없이 `BLOCKED`, 실행 안 됨. 경고는 MCP `pending_approval.warnings`와 웹 `tool.approval_request.warnings`에 |
| S3 | `AgentLoop`: `BLOCKED` 뒤 같은 응답의 나머지는 `SKIPPED`, 도구 없이 보고 |
| S4 | `pa host` caller: `always_allowed: true`면 요청자에게 묻지 않고 `pre_approved`로 실행, `approval`에 사유. `approval-mode: deny`면 거절 |
| S5 | `RequestClock`: 멈춘 동안 남은 시간이 줄지 않음, 겹친 멈춤, 멈춘 뒤 재개 |
| S6 | `RequestClocks.await`: 예산보다 오래 멈췄다 끝난 작업은 시간 초과가 아님. 멈추지 않으면 시간 초과 |
| S7 | CLI 세션: `tool.approval_state`로 그 요청의 시계가 멈추고 풀림. 다른 연결·모르는 실행 ID는 무시. 실행이 끝나면 풀림 |
| S8 | MCP 작업이 `waiting_approval`인 동안 그 작업의 시계가 멈춤 |
| S9 | `session.started`·`host.registered`의 `features`에 `tool.approval_state` |
