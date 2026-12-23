# Windows 데스크톱 앱 설계서 (구현용)

> **구현 상태 (2026-11-24)**: 1단계(D1~D5) 구현. 데스크톱 테스트 19개(`node --test`, Electron 없이)와 스모크(창 로드, 실제 서버 연결, 화면 확인, 답 한 번)를 Windows에서 확인했고, 설치 파일을 로컬에서 빌드해 설치본도 실행했습니다. Actions의 빌드·올리기와 설치·자동 업데이트는 `production` 배포 때 처음 확인합니다. 구현하며 정한 것은 `IMPLEMENTATION_NOTES.md`의 "Windows 데스크톱 앱 1단계". 기존 상세 설계서 0장(구현 에이전트 지침)을 그대로 적용하고, 결정 사항은 `docs/architecture/IMPLEMENTATION_NOTES.md`에 기록합니다.
> `pa`의 동작(도구·승인·세션)은 [cli-local-agent-design.md](cli-local-agent-design.md)와 그 머리말의 확장 설계서를 따릅니다. 이 문서는 그 위에 창 화면과 설치·업데이트를 더하는 부분만 정의합니다.

## 1. 개요

### 1.1 목표

Claude Code 데스크톱 앱처럼 **창에서 폴더를 열고 엠마와 대화하며, 엠마가 그 폴더에서 파일을 고치고 명령을 실행하는** Windows 앱을 만듭니다.

- 모델과 에이전트 루프는 지금처럼 서버(Gemma 4, Orchestrator)가 맡습니다.
- 파일·셸 도구와 승인은 `pa`와 **같은 코드**(`cli/src`)를 앱의 메인 프로세스(Node)에서 그대로 실행합니다. 도구 동작, 금지 명령, 항상 허용, 백그라운드 명령이 `pa`와 똑같습니다.
- 서버에는 `cli` 세션으로 접속합니다. 서버 코드는 바꾸지 않습니다(배포 설정만 3장).
- 설치 파일과 업데이트는 엠마 서버가 내보냅니다. `pa` 자동 업데이트([cli-auto-update-design.md](cli-auto-update-design.md))와 같은 원칙입니다.

| 문제 | 완료 기준 |
|---|---|
| `pa`는 터미널이라 긴 답·diff를 읽기 어렵고, 여러 줄 입력·승인·대화 고르기가 불편합니다 | Windows PC에서 서버 주소의 설치 파일로 설치 → 폴더 열기 → 대화·승인·중지·이어가기가 창에서 됨. `production` 배포 뒤 앱이 백그라운드로 새 버전을 받아 다시 시작할 때 적용 |

### 1.2 정한 것 (사용자 결정, 2026-11-19)

| 항목 | 결정 |
|---|---|
| 방식 | Electron. `pa`의 Node 코드를 그대로 재사용 |
| 1단계 범위 | 대화(폴더, 새 대화·목록·이어가기, 실시간 답, 도구 진행, 승인, 중지, 끼워 넣기). 작업 호스트(`pa host`)는 **2단계**(트레이 상주) |
| 답 표시 | 직접 만든 간단한 마크다운(코드 블록·인라인 코드·제목·목록·굵게·링크·인용). DOM 노드로만 만들고 `innerHTML`은 쓰지 않음. 새 라이브러리 없음 |
| 플랫폼 | Windows만. Mac에서는 개발 실행(`npm start`)만 |
| 라이브러리 | `electron` 45 계열(Node 24 내장), `electron-builder` 26(NSIS 설치 파일, 개발용), `electron-updater` 6. 구현할 때 출시 1주 넘은 최신 패치로 정확히 고정. `desktop/`에만 들어가고 `cli`·서버에는 의존성이 생기지 않음 |

### 1.3 범위 외 (1단계)

- 작업 호스트(`pa host`) → 2단계(7장).
- macOS·Linux 설치본, 코드 서명. 서명이 없어 첫 설치 때 Windows SmartScreen 경고가 한 번 나옵니다(업데이트는 경고 없음).
- 한 창에 여러 대화 탭. 폴더마다 창 하나이고, 창은 여러 개 열 수 있습니다.
- 웹 클라이언트 변경.

---

## 2. 구조

### 2.1 프로세스

```
┌ 렌더러 (창, 샌드박스) ─────────────┐  IPC (preload의 window.emma만)  ┌ 메인 프로세스 (Node 24) ──────────────────────────┐
│ renderer/app.js  화면·입력·승인 카드 │ ─── 보내기·중지·승인 답·대화 고르기 ─▶ │ controller.js  창 하나 = 폴더 하나                   │
│ renderer/markdown.js  답 표시        │ ◀── 화면 이벤트(답 조각·도구·승인 요청) ─ │   Session · ToolRunner · Approver · AllowList     │
└────────────────────────────────────┘                                     │   (cli/src 그대로)                                  │
                                                                           │ bridge-ui.js  Session·Approver의 ui 호출 → 화면 이벤트 │
                                                                           │ main.js  창·메뉴·로그인·자동 업데이트                 │
                                                                           └──────────────── WebSocket(cli 세션) ─▶ 엠마 서버 ───┘
```

- 렌더러는 서버에 직접 연결하지 않습니다. 토큰도 렌더러에 보내지 않습니다.
- `Session`·`Approver`는 화면 출력을 `ui` 객체로만 합니다. 앱은 터미널 `TerminalUi` 대신 같은 메서드를 가진 `BridgeUi`를 넘깁니다(2.4). `cli/src`는 고치지 않습니다.

### 2.2 폴더 구성

```text
desktop/
├─ package.json            # "type": "module", main: app/main.js. electron·electron-builder(dev), electron-updater
├─ electron-builder.yml    # NSIS(사용자별 설치), generic 업데이트, 파일 목록
├─ scripts/copy-cli.mjs    # ../cli/src → app/cli/ (prestart·pretest·predist에서 실행)
├─ app/                    # 설치본에 들어가는 것
│  ├─ main.js              # 앱 시작, 창 열기, 메뉴, 로그인 확인, 자동 업데이트
│  ├─ controller.js        # 창 하나의 세션: 연결·대화 시작/이어가기·보내기·중지·끼워 넣기·목록. IPC 처리
│  ├─ bridge-ui.js         # ui 메서드 → 화면 이벤트. ask()는 승인 카드의 답을 기다림
│  ├─ recent.js            # 최근 폴더 (userData/recent.json, 10개)
│  ├─ preload.cjs          # contextBridge로 window.emma만 노출 (샌드박스 preload는 CommonJS)
│  ├─ cli/                 # copy-cli가 복사 (git 제외)
│  └─ renderer/            # index.html, app.js, markdown.js, style.css
└─ test/                   # node --test (Electron 없이): bridge-ui, controller(가짜 Session), markdown
```

- `cli/src`를 복사해 쓰는 이유: electron-builder는 앱 폴더 밖 파일을 설치본에 넣지 않습니다. 개발 실행과 설치본이 같은 경로(`app/cli/`)를 쓰도록 실행 전에 항상 복사합니다.
- `cli/src/ui.js`(터미널 화면)도 함께 복사되지만 `factLines`·`sanitize`만 가져다 씁니다.

### 2.3 `pa`와 함께 쓰는 것

| 것 | 위치 | 효과 |
|---|---|---|
| 서버 주소·토큰 | `%APPDATA%\personal-agent\config.json` (`config.js`) | `pa login`을 했으면 앱은 로그인을 묻지 않음. 앱에서 바꾸면 `pa`도 바뀜 |
| 항상 허용 목록 | `%APPDATA%\personal-agent\approvals.json` (`allowlist.js`) | 같은 폴더에서 `pa`와 앱이 같은 목록을 씀 |
| 폴더 키 | `workspaceKey(root)` (호스트명 + 실제 경로) | 같은 폴더의 대화 목록이 `pa chats`와 같음. `pa -c`로 앱의 대화를 이어갈 수 있음 |
| 프로젝트 스킬 | `.agents/skills/*/SKILL.md` (`skills.js`) | `pa`처럼 세션 시작 때 보냄 |
| 잘린 출력 | 폴더의 `.pa/out/` | 같음 |

`session.start`의 `client`는 `pa`와 같고 `version`만 앱 버전입니다(`type: 'cli'`, `live: true`). 서버의 대화 목록에는 `cli`로 보입니다.

### 2.4 `BridgeUi` (ui 메서드 → 화면 이벤트)

`Session`·`Approver`가 부르는 메서드를 모두 구현하고, 렌더러에 `{type, …}` 이벤트를 보냅니다.

| ui 메서드 | 화면 이벤트 | 화면 |
|---|---|---|
| `status(state, detail)` | `status` | 아래 상태 줄의 "생각 중…" 등 |
| `draft(id, text)` | `draft` | 만들어지는 답. `id`가 바뀌면 새 말풍선 |
| (`send` 결과의 reply) | `reply` (`text`, `factLines(facts)`) | 답을 마크다운으로 확정하고 아래에 실제 결과 줄 |
| `activity` · `toolStart` · `toolDone` · `toolFailed` | `tool` | 접힌 한 줄(도구·대상·결과). 누르면 인자·출력 펼침 |
| `preview(lines)` | `preview` | 승인 카드의 본문(diff·명령·경고). 자동 허가·항상 허용일 때는 접힌 줄로 남김 |
| `ask(question, timeoutMs, signal)` | `approval` (`id`, `canKeep`, `timeoutMs`) | 승인 카드 버튼. 답이 오면 `'y'·'n'·'w'·'a'`, 시간이 지나면 `null`, `signal`이 끊기면 카드 닫음 |
| `modeChanged(mode)` | `mode` | 위쪽의 승인 모드 스위치 |
| `note` · `print` · `notice` · `processExited` · `hostTask` | `note` (`kind`) | 흐린 한 줄. 백그라운드 명령 끝은 `⏹ …` |
| `error(text)` | `error` | 빨간 한 줄 |
| `disconnected()` | `connection` (`false`) | 위쪽 띠 "서버 연결이 끊겼습니다 [다시 연결]" |

- `canKeep`: `Approver`가 만든 질문 글에 `[w]`가 있으면 true(셸 명령이고 항상 허용 목록이 있을 때). `Approver`를 바꾸지 않으려고 글로 판단하고, 테스트로 고정합니다.
- 모든 글은 렌더러에서 `textContent`나 마크다운 DOM 노드로만 넣습니다(4.3).

---

## 3. 서버·배포

서버 코드(app)는 바꾸지 않습니다. 설치 파일을 내보내는 설정과 CI만 더합니다.

### 3.1 nginx·compose

- `location /app/ { root /usr/share/nginx; add_header Cache-Control "no-cache"; }` (`/cli/`와 같은 방식, 없는 파일은 404)
- web 서비스에 `./dist/app:/usr/share/nginx/app:ro`.
- `deploy.sh`의 `update_to`에서 `docker compose up` 전에 `mkdir -p dist/app`(Docker가 root 소유로 만들지 않게).

| 파일 (`dist/app/`) | 내용 |
|---|---|
| `latest.yml` | electron-updater가 읽는 최신 버전·파일 이름·sha512 |
| `Emma-Setup-0.1.<N>.exe`, `.blockmap` | 설치 파일과 차등 다운로드용 블록 지도. 최근 3개 버전만 남김 |
| `Emma-Setup.exe` | 가장 최신 설치 파일의 복사본. 처음 설치할 때 받는 고정 주소 |

### 3.2 버전

- 앱 버전 = `0.1.<GitHub Actions run_number>`. 빌드할 때 `-c.extraMetadata.version`으로 넣고 `package.json`은 고치지 않습니다.
- `run_number`는 계속 커지므로 업데이트가 항상 "더 높은 버전"이 됩니다. electron-updater는 낮은 버전으로 내려가지 않으므로, 서버를 롤백해도 앱은 그대로입니다(드묾. 필요하면 다음 배포로 맞춤).

### 3.3 GitHub Actions (`deploy.yml`에 더함)

| job | 실행 환경 | 하는 일 |
|---|---|---|
| `changes` | ubuntu | 이번 push에서 `desktop/`, `cli/src`, `cli/package.json`이 바뀌었는지(`git diff --quiet <before> <sha> -- …`). 처음 push(before가 0)이면 바뀐 것으로 봄 |
| `desktop` | windows-latest, `needs: changes`, 바뀌었을 때만 | `cd desktop && npm ci && npm test && npm run dist -- -c.extraMetadata.version=0.1.<N>` → `release/`의 exe·blockmap·`latest.yml`을 artifact로 |
| `publish-desktop` | ubuntu, `needs: [deploy, desktop]` | artifact를 받아 Tailscale·SSH(배포와 같은 secret)로 서버 `dist/app/`에 올림: exe·blockmap → `Emma-Setup.exe` 복사 → 마지막에 `latest.yml`. 오래된 버전 정리 |

- 서버 배포(`deploy`)는 앱 빌드를 기다리지 않습니다. 앱 빌드가 실패해도 서버는 배포되고, 앱은 이전 버전으로 남습니다.
- `publish-desktop`은 서버 배포가 성공했을 때만 돕니다. 앱과 서버가 같은 커밋에서 나옵니다.
- `latest.yml`을 마지막에 올리므로, 새 `latest.yml`을 본 앱은 항상 새 설치 파일을 받습니다.
- 비용: private 저장소에서 Windows 실행기는 Linux보다 Actions 사용 시간을 더 씁니다. 그래서 앱이나 CLI가 바뀐 배포에서만 빌드합니다(한 번에 약 5분 예상).

### 3.4 테스트 워크플로

`desktop-test.yml`: `desktop/**`·`cli/**`가 바뀌면 ubuntu·windows에서 `cd desktop && npm ci && npm test`(Electron 실행 없이 `node --test`).

---

## 4. 앱

### 4.1 화면

```
┌ my-project — Emma ──────────────────────────────────────── 승인: [매번 묻기 | 자동 허가] ┐
│ + 새 대화          │ chat 42 · my-project                                                │
│ ─ 이 폴더 ─        │                                                                     │
│ chat 42  방금      │ 나  테스트 실패 원인 찾아줘                                            │
│ chat 37  어제      │ ▸ file_search "describe(" · 12개                                      │
│ chat 31  11-17     │ ▸ shell_exec npm test · exit 1 · 4초                                  │
│                    │ ┌ 승인 ─────────────────────────────────────────────────┐            │
│ [모든 폴더 보기]    │ │ src/calc.js  (2번째 줄 부근)                            │            │
│ [대화 찾기…]       │ │ - return a - b                                          │            │
│                    │ │ + return a + b                                          │            │
│                    │ │ [승인 Y] [거절 N] [자동 허가 A]                 4:51 남음 │            │
│                    │ └─────────────────────────────────────────────────────────┘            │
│                    │ 엠마  (마크다운 답)                                                    │
│                    │       ✓ 바꾼 파일: src/calc.js                                          │
│                    ├─────────────────────────────────────────────────────────────────────┤
│                    │ [메시지 입력 (Enter 보내기, Shift+Enter 줄바꿈)               ] [보내기] │
└────────────────────┴─────────────────────────────────────────────────────────────────────┘
 연결됨 · 생각 중… · 0.1.42                                       새 버전을 받았습니다 [다시 시작]
```

### 4.2 동작

| 동작 | 처리 |
|---|---|
| 앱 시작 | `config.json`에 주소·토큰이 없으면 로그인 화면(주소·토큰, 저장 전에 `connect.js`의 `probe`로 확인하고 `explain`으로 원인 표시). 있으면 시작 화면(최근 폴더, [폴더 열기]) |
| 폴더 열기 | 폴더마다 창 하나(이미 열린 폴더면 그 창을 앞으로). 연결 → 새 대화 시작 → 왼쪽에 이 폴더의 대화 목록(`listChats({workspaceKey})`, 20개). 연결 실패는 `probe`·`explain`으로 원인 표시 |
| 대화 고르기 | `reopen(chatId)` 뒤 `history(50)`(서버 최대)으로 앞의 메시지를 보여 줌. [모든 폴더 보기]는 `listChats()`, [대화 찾기]는 `query` |
| 새 대화 | `reopen(null)` |
| 보내기 | Enter. `send(text)`의 결과가 `reply`면 답 확정, `error`면 빨간 줄, `interrupted`면 "중지했습니다" |
| 작업 중 입력 | Enter로 `steer(text)`. 서버가 지원하지 않으면(`false`) 입력을 남겨 두고 "작업이 끝나면 보낼 수 있습니다" |
| 중지 | 작업 중에는 [보내기]가 [중지]로 바뀜. Esc도 같음. `cancel()` |
| 승인 모드 | 위쪽 스위치와 Shift+Tab. `approver.setMode` |
| 승인 카드 | Y·N·W·A 키와 버튼, 남은 시간 표시. 카드가 떠 있는 동안 창이 앞에 없으면 작업 표시줄 아이콘을 깜박임(`flashFrame`) |
| 연결 끊김 | `Session`의 재연결(3초 간격 5회)을 지나면 띠의 [다시 연결]로 `reopen(현재 대화)` |
| 창 닫기 | `session.close()`(백그라운드 명령도 종료, `pa`를 끝낼 때와 같음). 작업 중이면 "작업 중입니다. 닫을까요?" |

### 4.3 마크다운 (`renderer/markdown.js`)

- `parse(text)` → 블록 목록(순수 함수, Node 테스트). `render(blocks, document)` → DOM 노드. 글은 모두 `textContent`·`createTextNode`로 넣고 `innerHTML`은 쓰지 않습니다.
- 지원: ` ``` ` 코드 블록(언어 이름 표시, [복사] 버튼), 인라인 코드, `#`~`###` 제목, `-`·`*`·`1.` 목록(들여쓰기 2단계까지), `**굵게**`, `> 인용`, `---`, `[글](http(s)://…)` 링크.
- 링크는 `http:`·`https:`만 만들고, 누르면 메인 프로세스가 `shell.openExternal`로 기본 브라우저에 엽니다. 그 밖은 글로 남깁니다.
- 표와 그 밖의 문법은 고정폭 글꼴의 원문으로 보여 줍니다.
- 만들어지는 중인 답(`draft`)도 같은 방식으로 다시 그립니다(100ms에 한 번까지). 닫히지 않은 코드 블록은 끝까지 코드로 봅니다.

### 4.4 자동 업데이트

- 설치본(`app.isPackaged`)에서만 합니다. 로그인 뒤 `autoUpdater.setFeedURL({ provider: 'generic', url: '<서버>/app/' })`, 시작할 때와 6시간마다 확인합니다.
- `autoDownload: true`, `autoInstallOnAppQuit: true`. 백그라운드로 받고, 다 받으면 모든 창 아래에 "새 버전을 받았습니다 [다시 시작]". 누르지 않으면 앱을 끌 때 설치되고 다음 실행부터 새 버전입니다(`pa`와 같은 원칙).
- 작업 중인 창이 있으면 [다시 시작]이 "작업 중인 창이 있습니다. 다시 시작할까요?"를 묻습니다.
- 확인 실패(서버 꺼짐, 이전 서버라 404)는 조용히 넘어갑니다. 받은 파일의 sha512가 `latest.yml`과 다르면 electron-updater가 버립니다.

### 4.5 설치

- electron-builder NSIS `oneClick: true`, `perMachine: false`: 관리자 권한 없이 `%LOCALAPPDATA%\Programs\Emma`에 설치. 시작 메뉴·바탕 화면 바로 가기.
- `appId: com.personalagent.emma`, `productName: Emma`. 아이콘은 1단계에서 단순한 글자 아이콘.
- 처음 설치: Tailscale을 켠 PC의 브라우저에서 `http://<서버 Tailscale IP>:8088/app/Emma-Setup.exe`. SmartScreen의 "Windows의 PC 보호"가 뜨면 [추가 정보] → [실행].

---

## 5. 보안

| 위험 | 대응 |
|---|---|
| 렌더러에서 코드 실행(답에 섞인 HTML 등) | `contextIsolation`·`sandbox` 켬, `nodeIntegration` 끔, CSP `default-src 'self'; connect-src 'none'`, `innerHTML` 없음. 원격 페이지를 열지 않음(`will-navigate` 막음, 새 창은 http(s)만 외부 브라우저로) |
| 렌더러가 마음대로 도구 실행 | preload는 정해진 함수(보내기·중지·승인 답·대화 고르기·폴더 열기·모드)만 노출. 도구는 지금처럼 서버의 요청으로만, 승인을 거쳐 실행 |
| 토큰 노출 | 토큰은 메인 프로세스만 읽고 렌더러에 보내지 않음. 저장은 `pa`와 같은 `config.json` |
| 작업 범위 | `ToolRunner`의 폴더 밖 접근 금지, 금지 명령(`risk.js`), 승인은 `pa`와 같음 |
| 업데이트 바꿔치기 | 서버는 Tailscale 안에만 열림(WireGuard 암호화). `latest.yml`의 sha512로 확인. 코드 서명은 없음(`pa` 자동 업데이트와 같은 신뢰 범위) |

---

## 6. 구현 순서와 완료 기준

| 단계 | 내용 | 완료 기준 |
|---|---|---|
| D1 뼈대 | `desktop/` 패키지, `copy-cli`, main·preload·렌더러, 로그인(설정 공유), 시작 화면, 폴더 열기, 연결 | Mac에서 `npm start` → 실제 서버에 연결해 새 대화 시작 |
| D2 대화 | 보내기, 실시간 답, 마크다운, 도구 줄, 실제 결과 줄, 중지, 끼워 넣기, 대화 목록·이어가기·찾기, 알림, 연결 끊김 | Mac 개발 실행에서 6.2 CLI 처음 써보기(사용 가이드)와 같은 흐름이 창에서 됨 |
| D3 승인 | 승인 카드(diff·경고·남은 시간), Y·N·W·A, 모드 스위치, 작업 표시줄 깜박임 | 사용 가이드 6.3(승인과 실제 결과 표시)이 창에서 됨 |
| D4 설치·업데이트 | electron-builder 설정, electron-updater, nginx `/app/`, compose, `deploy.sh`, Actions(`changes`·`desktop`·`publish-desktop`), `desktop-test.yml` | `production` 배포 → Windows PC에서 `Emma-Setup.exe` 설치·실행 → 다시 배포 → 앱이 새 버전을 받고 다시 시작 뒤 버전이 바뀜 |
| D5 문서 | 사용 가이드 새 장(설치·화면·승인·업데이트), 배포 가이드(`dist/app`, Actions), README, 상세 설계서, IMPLEMENTATION_NOTES | 문서만으로 새 Windows PC에 설치할 수 있음 |

### 6.1 테스트

- `desktop/test` (`node --test`, Electron 없이)
  - `bridge-ui`: ui 메서드마다 이벤트, `ask`의 답·시간 초과(`null`)·`signal` 취소, `[w]`로 `canKeep`.
  - `controller`: 가짜 `Session`으로 보내기·작업 중 끼워 넣기(지원·미지원)·중지·새 대화·이어가기(history 50)·목록, 연결 실패 안내.
  - `markdown`: 블록별 파싱, 닫히지 않은 코드 블록, `javascript:` 링크는 글로, HTML 태그는 글로.
- 수동: Mac 개발 실행(D1~D3), Windows 설치·업데이트(D4).
- 스모크 (사람이 창을 보지 않고 확인, `app/main.js`). 에이전트는 `stop_when: ^SMOKE_`로 끝낼 수 있습니다.
  - `EMMA_SMOKE=1`: 첫 화면(로그인·시작)을 그리면 `SMOKE_OK <화면>`을 찍고 끝냅니다.
  - `EMMA_SMOKE_FOLDER=<폴더>`: 그 폴더로 서버에 연결해 새 대화를 시작하고 `SMOKE_CHAT <번호>`.
  - `EMMA_SMOKE_UI=1`: 모델을 부르지 않고 이 창의 `BridgeUi`로 답 조각·도구 줄·미리보기·승인 카드·답을 보내고, 승인 카드의 첫 버튼을 눌러 `SMOKE_UI <승인 답> <화면 요약 JSON>`(카드·도구 줄·코드 블록·실제 결과 줄의 수, 상태 줄이 입력 칸 아래인지).
  - `EMMA_SMOKE_SEND=<글>`: 보내서 `SMOKE_REPLY <결과 type> <답 앞 80자>`와 `SMOKE_VIEW <화면 요약 JSON>`.
  - 실패하면 `SMOKE_FAIL <이유>`, 렌더러의 오류 로그는 `SMOKE_CONSOLE`. VS Code 안의 터미널처럼 `ELECTRON_RUN_AS_NODE=1`이 있는 곳에서는 그 변수를 지우고 실행합니다(있으면 Electron이 Node로 돎).

---

## 7. 2단계: 트레이 작업 호스트 (참고, 1단계 뒤 별도 결정)

- 앱을 닫아도 트레이에 남아 지정한 폴더들에서 `pa host`처럼 작업 호스트로 등록(`Session.register`)합니다. 폴더마다 이름·승인 방식(`caller`·`local`)·읽기 전용을 정하고, Windows 로그인 때 자동 시작합니다.
- 앱 업데이트를 받으면 진행 중인 작업이 없을 때 스스로 다시 시작해, `pa host`처럼 두 번 다시 켤 필요가 없게 합니다.
- `--approve local`의 승인은 트레이 알림 → 승인 카드 창으로 받습니다.
