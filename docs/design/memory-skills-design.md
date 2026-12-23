# 기억·스킬·대화 검색 상세 설계서 (구현용)

> [agent-platform-ideas.md](../research/agent-platform-ideas.md)의 제안 순서 3번(C2 → M1 → S1 → M2)을 구현하기 위한 설계입니다.
>
> **구현 상태 (2026-11-18)**: 전부 구현. 서버 테스트 384개, CLI 테스트 131개 통과(CLI의 Windows 전용 3개는 macOS에서 건너뜀). 실제 Gemma로는 확인하지 않았습니다. 구현하며 정한 것은 `IMPLEMENTATION_NOTES.md`의 "기억·스킬·대화 검색".
> 기존 상세 설계서 0장(구현 에이전트 지침)을 그대로 적용하고, 결정 사항은 `docs/architecture/IMPLEMENTATION_NOTES.md`에 기록합니다.

## 1. 개요

### 1.1 배경

| 문제 | 근거 |
|---|---|
| 대화가 끝나면 아무것도 이어지지 않습니다. "번역은 히라가나만", "빌드는 deploy.ps1"처럼 매번 같은 말을 프롬프트나 지시에 다시 적습니다 | 상세 설계서 1.3(장기 기억 범위 외), [emma_instruction.md](../feedback/emma_instruction.md) |
| 반복 작업의 절차(ThirstSwap 배포 등)를 호출자가 `run_task` 지시에 매번 적습니다 | 06 피드백 5.3 |
| 모델이 지난 대화를 찾을 길이 없습니다. 사람만 `pa chats`·MCP `list_chats`로 목록을 봅니다 | |

### 1.2 목표

| 항목 | 완료 기준 |
|---|---|
| C2 프롬프트 고정 | 기억·스킬 목록은 세션이 시작될 때 한 번 만들어 그 세션의 모든 요청에 같은 글자로 붙음. 세션 중 바뀐 기억은 다음 세션부터 프롬프트에 들어감 |
| M1 기억 | 사용자 정보(1,000자)와 메모(2,000자)를 서버에 두고 세션 시작 때 프롬프트에 붙임. `memory` 도구로 더하기·바꾸기·빼기, 승인을 거침 |
| S1 스킬 | `.agents/skills/<이름>/SKILL.md`의 이름·설명 목록을 프롬프트에, 본문은 `skill_view`로. 서버 작업 공간과 PC 프로젝트 둘 다. MCP `run_task`의 `skill` |
| M2 대화 검색 | `chat_search`로 지난 대화를 찾고 `chat_read`로 읽음. `pa chats --search`, MCP `list_chats`의 `query` |

### 1.3 범위 외

- 벡터 검색·임베딩, 일별 메모, 압축 전 기억 저장, 자기 개선 리뷰(아이디어 문서 3장).
- 엠마가 스킬을 만들거나 고치는 기능. 스킬은 사람이나 호출자가 파일로 씁니다.
- 기억을 보고 고치는 웹·pa 화면: 엠마에게 물어보고 고치게 합니다(프롬프트에 전체가 있음).
- 스킬의 실행 파일 조건(`requires_bins`): PC에서 명령이 있는지 따로 확인해야 해서 넣지 않습니다. OS 조건(`os`)만 둡니다.

---

## 2. 주요 결정

| 항목 | 결정 | 이유 |
|---|---|---|
| 고정 단위 | 세션: WebSocket 연결(웹 탭, `pa` 실행), MCP 작업 하나. 세션을 시작할 때 만들고 그 세션이 끝날 때까지 그대로 | llama-server 프롬프트 캐시가 깨지지 않게(시스템 프롬프트가 바뀌면 3만 토큰을 다시 처리) |
| 세션 중 바뀐 기억 | 프롬프트는 그대로 두고, `memory` 도구 결과에 지금의 전체 목록을 돌려줌 | 모델은 대화 안의 도구 결과로 바뀐 내용을 봄. 별도 알림 메시지가 필요 없음 |
| 기억 저장 위치 | MySQL `memory_entry` 표 (Flyway V4) | 서버 작업 공간에 파일로 두면 웹의 파일 도구가 검사 없이 고칠 수 있음. 여러 세션이 동시에 써도 안전 |
| 기억 상한 | 사용자 정보(`user`) 1,000자, 메모(`memory`) 2,000자, 항목 하나 300자. 넘으면 `MEMORY_FULL`과 지금 목록 | Hermes 값(1,375·2,200)을 32k 컨텍스트에 맞춰 줄임 |
| 기억 쓰기 승인 | `memory`는 위험 도구(승인 필요) | 기억은 다음 모든 세션의 프롬프트에 들어감. 지금의 승인 흐름(웹 창, `pa` 질문, MCP 요청자)을 그대로 씀 |
| 기억 내용 검사 | 한 줄로 만들고(줄바꿈 → 공백), 제어·보이지 않는 문자, 모델 제어 토큰(`<\|…\|>`), "이전 지시를 무시" 류 문장은 거절 | 프롬프트에 들어가는 글자라 주입을 막음 |
| 스킬 위치 | 작업 폴더의 `.agents/skills/<이름>/SKILL.md`. 서버는 `/workspace/.agents/skills/`, PC는 프로젝트의 `.agents/skills/` | 아이디어 문서의 `.pa/skills/`는 2번 묶음의 `.pa/.gitignore`(`*`) 때문에 git에 안 잡힘. `.agents/skills`는 여러 에이전트 도구가 쓰는 위치 |
| 스킬 형식 | YAML 머리말 `name`(없으면 폴더 이름), `description`(필수), `os`(선택: `windows`·`macos`·`linux` 또는 목록) + 본문 | Anthropic·Hermes·OpenClaw 스킬과 같은 꼴 |
| PC 스킬 전달 | `pa`가 시작할 때 `.agents/skills/*/SKILL.md`를 읽어 `session.start`·`host.register`의 `skills`로 원문을 보냄. 서버가 머리말을 해석 | 파서를 서버 한 곳에 둠(pa는 외부 의존성 없음). 세션 고정 규칙과 맞음 |
| 같은 이름 | PC 프로젝트 스킬이 서버 스킬보다 우선 | 프로젝트에 맞춘 절차가 더 구체적 |
| 스킬 목록 상한 | 프롬프트의 목록은 1,500자. 넘으면 설명을 줄이고, 그래도 넘으면 이름만 | 32k 컨텍스트 |
| 스킬 수·크기 | 세션당 50개, `SKILL.md` 하나 32KB, PC가 보내는 합계 256KB | WebSocket 메시지 1MB 한도 안 |
| 대화 검색 방식 | 사용자·엠마 메시지 본문에서 띄어쓰기로 나눈 낱말이 모두 들어간 것(대소문자 무시), 최신순 | FULLTEXT 색인(ngram)보다 단순하고 한국어 부분 일치에 맞음. 한 사람의 대화량에서는 충분히 빠름 |
| 도구 노출 | `memory`·`chat_search`·`chat_read`는 웹·CLI·MCP·작업 호스트 세션. `skill_view`는 그 세션에 스킬이 있을 때만 | 쓸 수 없는 도구 정의로 프롬프트를 늘리지 않음 |

---

## 3. 세션 시작 스냅샷 (C2)

`PromptSnapshots` 빈: 세션 ID → `Snapshot(text, skills)`. 최근 300개 세션까지 기억합니다.

| 세션 | 만드는 때 | 담는 것 |
|---|---|---|
| 웹 채팅, `pa` | `session.start` | 기억 + 서버 스킬(+ `pa`가 보낸 스킬) |
| MCP (서버 작업 공간) | 작업을 시작할 때 | 기억 + 서버 스킬 |
| MCP (작업 호스트) | 작업을 시작할 때 | 기억 + 호스트가 등록 때 보낸 스킬 + 서버 스킬 |

시스템 프롬프트 = 세션 유형별 프롬프트 + 빈 줄 + 스냅샷 글자(비었으면 붙이지 않음). worker 프롬프트에는 붙이지 않습니다. 스냅샷이 없는 세션(서버 재시작 직후 등)은 첫 요청 때 만듭니다.

```text
## 기억 (세션을 시작할 때의 내용. 바꾸려면 memory 도구)
사용자 (340/1000자)
- 답은 한국어로 짧게 한다
메모 (120/2000자)
- ThirstSwap 빌드·배포는 tools\build\deploy.ps1 -Background 후 -Status로 확인

## 스킬 (해당하는 작업이면 먼저 skill_view로 절차를 읽고 따릅니다)
- thirstswap-deploy: ThirstSwap을 빌드해 MO2에 설치하고 해시로 확인 (프로젝트)
- server-backup: 홈 서버 백업 상태 확인 (서버)
```

---

## 4. 기억 (M1)

### 4.1 표 (`V4__memory.sql`)

| 열 | 형식 |
|---|---|
| `pid` | BIGINT 자동 증가 |
| `user_id` | VARCHAR(50) |
| `target` | VARCHAR(10): `user`(사용자 정보), `memory`(메모) |
| `content` | VARCHAR(300) |
| `create_dt`, `dt_up` | DATETIME |

### 4.2 `memory` 도구 (위험)

```json
{"action": "add | replace | remove", "target": "user | memory", "content": "새 내용", "old_text": "바꾸거나 뺄 항목의 일부"}
```

| action | 동작 | 오류 |
|---|---|---|
| `add` | `content`를 더함. 글자 그대로 같은 항목이 있으면 그대로 두고 성공 | 상한을 넘으면 `MEMORY_FULL` |
| `replace` | `old_text`가 들어 있는 항목 하나를 `content`로 바꿈 | 맞는 항목이 0개·2개 이상이면 `MEMORY_MATCH_ERROR` |
| `remove` | `old_text`가 들어 있는 항목 하나를 뺌 | 위와 같음 |

- 결과: `{"ok": true, "target": "user", "entries": ["…"], "usage": "340/1000"}`(두 대상 모두의 지금 목록).
- `MEMORY_FULL`의 메시지에 지금 항목을 넣어, 모델이 줄이거나 빼고 다시 하게 합니다.
- 내용 검사(2장)에 걸리면 `INVALID_ARGUMENTS`.

### 4.3 프롬프트

`main-system`·`main-cli`·`main-mcp`·`main-mcp-host`에 한 줄: "사용자가 앞으로도 지킬 선호나 사실(호칭, 답하는 방식, 프로젝트 규칙 등)을 말하거나 기억하라고 하면 memory 도구로 짧게 저장합니다. 이번 일에만 쓰는 내용은 저장하지 않습니다." MCP 프롬프트는 "요청자가 기억하라고 할 때만".

---

## 5. 스킬 (S1)

### 5.1 파일

```markdown
---
name: thirstswap-deploy
description: ThirstSwap을 빌드해 MO2에 설치하고 해시로 확인
os: windows
---
1. `powershell -File tools\build\deploy.ps1 -Background`
2. `powershell -File tools\build\deploy.ps1 -Status`를 DEPLOY_DONE이 나올 때까지 …
```

- `name`: 영문 소문자·숫자·`-`·`_`, 64자. 없으면 폴더 이름. 규칙에 맞지 않거나 `description`이 없으면 그 스킬은 건너뜁니다(서버 로그).
- `os`: `windows`(`win32`), `macos`(`darwin`), `linux`. 세션의 OS(웹·서버 MCP는 서버 OS인 linux)와 맞지 않으면 목록에서 뺍니다.
- 본문 안의 상대 경로는 프로젝트(서버면 작업 공간) 기준입니다. 엠마는 `file_read`로 같은 폴더의 다른 파일을 읽을 수 있습니다.

### 5.2 프로토콜

| 메시지 | 추가 |
|---|---|
| `session.start`의 `client` (cli), `host.register` | `skills: [{"dir": "thirstswap-deploy", "content": "<SKILL.md 원문>"}]` |
| MCP `list_clients` | 호스트마다 `skills`(이름 목록) |
| MCP `run_task` | `skill`(이름). 스킬 본문을 지시 앞에 `[스킬: 이름]` 머리와 함께 붙임. 없는 이름이면 오류와 쓸 수 있는 이름 |

### 5.3 `skill_view` 도구

`{"name": "thirstswap-deploy"}` → 본문(머리말 뺌). 앞에 `[스킬 thirstswap-deploy (프로젝트 .agents/skills/thirstswap-deploy)]` 한 줄. 이 세션의 스냅샷에 없는 이름이면 `UNKNOWN_SKILL`과 쓸 수 있는 이름.

---

## 6. 대화 검색 (M2)

| 도구 | 인자 | 결과 |
|---|---|---|
| `chat_search` | `query`(2~100자), `limit`(1~20, 기본 10) | `[{"chat_id", "title", "seq", "role", "at", "snippet"}]` 최신순. `snippet`은 첫 낱말 앞뒤 200자 |
| `chat_read` | `chat_id`, `around`(검색 결과의 `seq`, 선택), `limit`(1~30, 기본 10) | 그 대화의 사용자·엠마 메시지. `around`가 있으면 그 앞뒤, 없으면 최근. 메시지 하나는 1,000자까지 |

- 검색 대상은 사용자·엠마 메시지의 본문입니다(도구 결과 제외).
- `chat.list`(WebSocket)와 MCP `list_chats`에 `query`: 그런 메시지가 있는 대화만.
- `pa chats --search "<낱말>"`.
- 프롬프트(`main-system`·`main-cli`·`main-mcp`·`main-mcp-host`)에 한 줄: "예전 대화의 내용이 필요하면 chat_search로 찾고 chat_read로 읽습니다."

---

## 7. 테스트

| ID | 내용 |
|---|---|
| C1 | 같은 세션의 두 요청은 시스템 프롬프트가 같음(중간에 기억을 바꿔도). 새 세션은 바뀐 기억을 담음 |
| M1 | 더하기·같은 항목·바꾸기·빼기·상한·맞는 항목 0개와 2개·내용 검사, 결과의 지금 목록 |
| M2 | 웹 세션에서 `memory`가 승인을 거쳐 저장되고 다음 세션 프롬프트에 들어감 |
| S1 | 머리말 해석(이름 기본값, 설명 없음, 잘못된 이름, `os`), 서버 작업 공간 스킬, PC 스킬과 같은 이름이면 PC 우선, 목록 상한 |
| S2 | `skill_view` 본문·없는 이름, 스킬이 없으면 도구를 넣지 않음 |
| S3 | MCP `run_task`의 `skill`(서버·호스트), `list_clients`의 `skills` |
| H1 | `chat_search`의 낱말 AND·대소문자·`%`·`_` 이스케이프·최신순, `chat_read`의 `around` |
| H2 | `chat.list`·`list_chats`의 `query` |
| P1 | `pa`가 `.agents/skills`를 읽어 `session.start`·`host.register`로 보냄(크기·개수 상한), `pa chats --search` |
