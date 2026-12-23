# CLI 자동 업데이트 설계서 (구현용)

> **구현 상태 (2026-11-19)**: 구현. 기존 상세 설계서 0장(구현 에이전트 지침)을 그대로 적용하고, 결정 사항은 `docs/architecture/IMPLEMENTATION_NOTES.md`에 기록합니다.

## 1. 개요

| 문제 | 완료 기준 |
|---|---|
| `pa`는 저장소 폴더를 가리키는 링크로 설치되어 PC마다 `git pull`해야 최신이 됩니다. 서버 배포와 PC 업데이트가 따로라, main에 먼저 들어간 CLI가 아직 배포되지 않은 서버에 붙거나 그 반대가 생깁니다 | `production`을 배포하면 각 PC의 `pa`가 다음 실행부터 서버와 같은 버전으로 돎. PC에 저장소가 없어도 설치·업데이트됨 |

정한 것(사용자 결정, 2026-11-19):
- 업데이트는 **엠마 서버**에서 받습니다(GitHub 아님). 서버가 자기와 짝이 맞는 `pa`를 나눠 주므로 프로토콜이 어긋나지 않고, Tailscale 안에서 GitHub 인증 없이 동작합니다.
- 새 버전은 **백그라운드로 받고 다음 실행부터** 적용합니다. 시작이 느려지지 않고, 이번 실행은 이전 버전으로 끝까지 돕니다.

범위 외:
- 실행 중인 `pa host`의 자동 재시작. 다른 `pa`처럼 다음 실행부터 적용됩니다.
- 특정 버전 고정·되돌리기 명령. 서버를 롤백하면 PC도 그 버전으로 따라갑니다(3.1).
- 데스크톱 앱(Electron). 별도 설계서 [desktop-app-design.md](desktop-app-design.md)로 진행합니다.

---

## 2. 흐름

```
production 배포 ─ deploy.sh: git reset → scripts/pack-cli.sh → dist/cli/{pa.tgz, version.json} → docker compose up
                                                                    │ (web 컨테이너에 읽기 전용 마운트)
pa 시작 ─ GET http://<서버>:8088/cli/version.json ─ build가 다르면 ─ npm install -g http://<서버>:8088/cli/pa.tgz (백그라운드)
                                                                    └ 다음 실행부터 새 버전
```

---

## 3. 서버: 묶음 만들기와 내보내기

### 3.1 build

- `build` = `cli/bin`, `cli/src`, `cli/package.json`을 마지막으로 바꾼 커밋의 SHA(`git log -1 --format=%H -- …`).
- 서버만 바뀐 배포, CLI 테스트만 바뀐 커밋에서는 그대로라 PC가 다시 받지 않습니다.
- 서버를 이전 커밋으로 롤백하면 이전 `build`가 되고, PC도 다음 실행에 그 버전을 받습니다(다르면 받음, 높고 낮음은 따지지 않음).
- 화면에는 앞 7자를 씁니다. `git log`에서 그대로 찾을 수 있습니다.

### 3.2 `scripts/pack-cli.sh`

- 지금 체크아웃된 커밋(`HEAD`)에서 만듭니다. `git archive`로 추적 중인 파일만 넣습니다.

| 파일 | 내용 |
|---|---|
| `dist/cli/pa.tgz` | `package/{bin, src, package.json, build.json}`. npm이 tarball 주소로 설치하는 형식. `build.json` = `{"build": "<SHA>"}` |
| `dist/cli/version.json` | `{"build": "<SHA>"}` |

- `dist/` 안의 임시 폴더에서 만든 뒤 `pa.tgz` → `version.json` 순서로 옮겨 바꿔 끼웁니다(같은 파일 시스템이라 원자적). 배포 중에 받는 PC가 반쯤 쓴 파일을 받지 않고, 새 `version.json`을 본 PC는 새 `pa.tgz`를 받습니다.
- `deploy.sh`의 `update_to`에서 `git reset` 뒤, `docker compose up` 전에 실행합니다(롤백 때도). 스크립트가 없는 이전 커밋으로 롤백할 때는 건너뜁니다.
- `dist/`는 git에 넣지 않습니다. 배포 없이 직접 띄우는 서버는 `docker compose up` 전에 한 번 실행합니다(그 전에 띄우면 Docker가 `dist/cli`를 root 소유로 만들어 쓰지 못함).

### 3.3 nginx

- `/cli/` → `dist/cli`(web 컨테이너의 `/usr/share/nginx/cli`, 읽기 전용). `Cache-Control: no-cache`.
- 없는 파일은 `index.html`로 돌리지 않고 404입니다. `pa`는 404를 "자동 업데이트를 모르는 서버"로 보고 넘어갑니다.
- 토큰 없이 받습니다. 웹의 `app.js`와 같은 공개 범위(서버 Tailscale IP와 127.0.0.1에만 열림)이고, CLI 코드는 비밀이 아닙니다.

---

## 4. CLI

### 4.1 설치 종류

| 설치 | 구별 | 자동 업데이트 |
|---|---|---|
| 서버 묶음 `npm install -g http://<서버>:8088/cli/pa.tgz` | 패키지에 `build.json` 있음 | 함 |
| 저장소 링크 `npm install -g <저장소>/cli` (개발) | `build.json` 없음 | 안 함. 지금처럼 `git pull` |

### 4.2 시작할 때 (`src/update.js`)

서버에 연결하는 명령(대화형, `-p`, `chats`, `host`)에서만 합니다. `login`, `check`, `approvals`, `help`, `version`은 하지 않습니다.

1. 지난 실행이 시작한 업데이트의 결과를 판단해 안내 한 줄을 stderr에 씁니다(4.3).
2. `GET /cli/version.json`(3초 제한). 실패하거나 200이 아니면 조용히 넘어갑니다.
3. `build`가 설치된 것과 다르면 설정 폴더의 `update.json`을 배타적으로(`wx`) 만들고, `npm install -g <서버>/cli/pa.tgz`를 분리된 프로세스로 실행합니다. 출력은 `update.log`. `pa`는 기다리지 않고 그대로 시작합니다.
   - `update.json` = `{"build", "pid", "startedAt"}`. 이미 있으면(다른 `pa`가 먼저 시작) 새로 시작하지 않습니다.
   - Windows는 `npm`이 `npm.cmd`라 셸로 실행하고 창을 숨깁니다.

### 4.3 지난 업데이트의 결과

| `update.json` 상태 | 판단 | 안내 |
|---|---|---|
| `build`가 지금 설치된 것과 같음 | 성공 | `pa를 새 버전(abc1234)으로 업데이트했습니다` |
| npm 프로세스가 살아 있고 시작한 지 10분 안 | 받는 중 | 없음. 확인도 새로 하지 않음 |
| 그 밖 | 실패 | `pa 자동 업데이트에 실패했습니다 (기록: <update.log>). 직접 설치: npm install -g <주소>` |

- 성공·실패를 판단하면 `update.json`을 지우고 2번부터 계속합니다. 실패가 계속되면 실행할 때마다 다시 시도하고 안내합니다.
- npm 종료 코드를 따로 받지 않습니다. 설치된 `build`가 바뀌었는지가 실제 결과입니다.

### 4.4 알아 둘 점

- 실행 중인 `pa`는 시작할 때 코드를 모두 읽어 두므로(동적 `import`는 Node 내장 모듈뿐) 설치 중에 파일이 바뀌어도 영향이 없습니다.
- npm 전역 설치에 관리자 권한이 필요한 PC(Linux의 시스템 Node 등)는 실패 안내가 계속 나옵니다. npm 전역 폴더를 홈으로 옮깁니다(사용 가이드 4.8).
- `pa -v`: `0.1.0 (abc1234)`, 저장소 링크 설치는 `0.1.0 (저장소 링크)`.

---

## 5. 옮겨 가기

- 서버를 먼저 배포합니다. 이전 서버는 `/cli/version.json`이 없어 `pa`가 업데이트 없이 그대로 동작합니다.
- 기존 PC는 한 번 `npm install -g http://<서버 Tailscale IP>:8088/cli/pa.tgz`로 다시 설치합니다(저장소 링크를 덮어씀). 이후 저장소 폴더는 필요 없습니다.

## 6. 테스트

- `cli/test/update.test.js`: 개발본은 확인하지 않음, `build`가 같음·다름·서버 404, 지난 결과(성공·받는 중·실패), 동시에 시작한 두 번째 `pa`는 설치하지 않음.
- 수동: `scripts/pack-cli.sh`로 만든 묶음을 임시 서버로 내보내고, 임시 npm 전역 폴더에 설치 → 오래된 `build`로 바꿔 실행 → 백그라운드 설치 → 다음 실행의 성공 안내.
