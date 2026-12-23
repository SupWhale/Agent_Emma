# 문서 지도

엠마(개인 에이전트)의 문서를 종류별 폴더로 나눴습니다. 처음이면 **사용 가이드**, 구조를 보려면 **상세 설계서 3·4장**부터 읽습니다.

| 폴더 | 종류 | 읽는 사람 |
|---|---|---|
| [guides/](guides/) | 사용·배포 가이드 | 엠마를 쓰거나 서버를 운영하는 사람 |
| [architecture/](architecture/) | 전체 구조(상세 설계서)와 구현 기록 | 코드를 고치는 사람, 코드 에이전트 |
| [design/](design/) | 기능별 확장 설계서 | 그 기능을 고치거나 확인하는 사람 |
| [feedback/](feedback/) | MCP 운영 피드백, 개선안, 실제 작업 지시문 | 설계 근거를 찾는 사람 |
| [research/](research/) | 다른 에이전트 플랫폼 조사와 적용 후보 | 다음 기능을 고르는 사람 |

## guides — 가이드

| 문서 | 내용 |
|---|---|
| [personal-agent-user-guide.md](guides/personal-agent-user-guide.md) | 웹·CLI(`pa`)·데스크톱 앱·MCP 사용법, 승인, 기억·스킬·지난 대화 찾기 |
| [personal-agent-deployment.md](guides/personal-agent-deployment.md) | 서버 초기 설정, Tailscale, GitHub Actions 배포(`production`)와 데스크톱 앱 빌드·올리기, 로그 |

## architecture — 구조와 구현 기록

| 문서 | 내용 |
|---|---|
| [personal-agent-detailed-design.md](architecture/personal-agent-detailed-design.md) | 상세 설계서. 3장 구성·세션별 기능 배치·요청 흐름, 4장 저장소·패키지, 5장 설정, 7·8장 MySQL·Redis, 13장 프로토콜 요약, 17~19장 Docker·프롬프트·웹 (2026-11-18 코드 기준) |
| [IMPLEMENTATION_NOTES.md](architecture/IMPLEMENTATION_NOTES.md) | 설계와 다르게 구현했거나 설계에 없던 결정, 실측 결과 (날짜순) |

설계서끼리 다르면 **IMPLEMENTATION_NOTES → 확장 설계서 → 상세 설계서** 순서로 우선합니다.

## design — 기능별 확장 설계서

에이전트·클라이언트

| 문서 | 기능 | 구현 |
|---|---|---|
| [cli-local-agent-design.md](design/cli-local-agent-design.md) | CLI `pa`: 도구를 내 PC에서 실행, 로컬 승인 | 2026-10 |
| [chat-history-mcp-design.md](design/chat-history-mcp-design.md) | 대화 목록·이어가기, MCP 서버(`run_task` 등) | 2026-10 |
| [model-streaming-design.md](design/model-streaming-design.md) | 모델 응답 스트리밍과 실시간 표시 | 2026-10 |
| [mcp-host-design.md](design/mcp-host-design.md) | MCP 작업을 내 PC에서 실행하는 작업 호스트(`pa host`) | 2026-10 |
| [approval-safety-design.md](design/approval-safety-design.md) | 금지 명령·위험 경고, 항상 허용, 승인 대기 시간 제외 | 2026-11-18 |
| [tool-results-design.md](design/tool-results-design.md) | 잘린 셸 출력 저장, 이어 읽기, 덮어쓰기 전 읽기 확인, 공백 허용 수정, 구문 검사 | 2026-11-18 |
| [memory-skills-design.md](design/memory-skills-design.md) | 장기 기억, 스킬, 지난 대화 검색, 세션 시작 때 고정하는 프롬프트 | 2026-11-18 |
| [loop-control-design.md](design/loop-control-design.md) | 뺀 대화 기록, MCP 재시작 후 이어 실행·중복 방지, worker 묶음, 도구 집합, 실행 중 끼워 넣기 | 2026-11-18 |
| [background-schedule-design.md](design/background-schedule-design.md) | `pa`의 백그라운드 명령, 예약 작업, `run_task`의 `server` | 2026-11-18 |
| [cli-auto-update-design.md](design/cli-auto-update-design.md) | `pa`를 서버에서 설치하고 백그라운드로 자동 업데이트 | 2026-11-19 |
| [desktop-app-design.md](design/desktop-app-design.md) | Windows 데스크톱 앱(Electron): 폴더를 열고 창에서 대화·승인, 서버에서 설치·자동 업데이트 | 2026-11-24 (1단계) |


## feedback — 운영 피드백

| 문서 | 내용 |
|---|---|
| [06_엠마_피드백.md](feedback/06_엠마_피드백.md) | 1차 피드백 (ThirstSwap 11~12차 세션): 승인 부담, 지어낸 분석 |
| [08_엠마_피드백_2.md](feedback/08_엠마_피드백_2.md) | 2차 피드백 (18차 세션): 덜 실행, 긴 출력 옮겨 적기 |
| [09_엠마_피드백_2_개선안.md](feedback/09_엠마_피드백_2_개선안.md) | 2차 개선안과 구현 결과(`commands`, `stop_when`) |
| [10_엠마_피드백_데스크톱앱.md](feedback/10_엠마_피드백_데스크톱앱.md) | 3차 피드백 (데스크톱 앱 구현): 설계서 통째로 vs 작업 카드·스모크, 끼워 넣기를 바꾸기로 처리. 조치 결과(`file_edit` 끼워 넣기, 코드만 적은 답 되묻기, 거절 사유 유지) |
| [emma_instruction.md](feedback/emma_instruction.md) | MCP로 맡긴 실제 작업 지시문 예 |

## research — 조사

| 문서 | 내용 |
|---|---|
| [agent-platform-ideas.md](research/agent-platform-ideas.md) | Hermes Agent·OpenClaw에서 가져올 설계 후보와 진행 상황 (1~5번 묶음은 2026-11-18 구현) |

## 문서를 더하거나 고칠 때

- 새 기능의 설계서는 `design/<기능>-design.md`로 두고, 머리말에 **구현 상태**(날짜, 테스트 결과)와 관련 설계서를 적습니다. 구현하며 바꾼 결정은 `IMPLEMENTATION_NOTES.md`에 날짜와 함께 남깁니다.
- 새 설계서를 더하면 상세 설계서 머리말의 확장 목록, 바뀐 장(구성·패키지·데이터·프로토콜), 이 지도, 저장소 [README](../README.md)의 링크를 함께 고칩니다.
- 같은 폴더의 문서는 파일 이름만으로, 다른 폴더는 `../design/…`처럼 상대 경로로 링크합니다. 코드 주석에서는 `docs/design/…`처럼 저장소 기준 경로를 씁니다.
