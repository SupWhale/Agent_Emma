---
name: readme-screenshots
description: README 스크린샷 찍기 — 웹 클라이언트(web/)와 pa 터미널 화면을 실제 엠마 서버에 붙여 헤드리스 Edge로 캡처한다. Use to screenshot the web client or the pa CLI for README or docs images.
---

# README 스크린샷 찍기

`docs/images/`의 `web-chat.png`·`web-approval.png`(웹 클라이언트)와 `pa-cli.png`(pa 터미널)를 이 방법으로 찍었다.
화면은 실제 엠마 서버와 대화해서 만든다. 서버에 데모 대화가 생기고, 웹 데모는 서버 작업 공간의 `readme-demo/`에 파일을 만든다. 요청 하나에 1~3분 걸린다.

## 준비

- Windows, Microsoft Edge(Chrome 같은 다른 Chromium 계열 브라우저면 `SHOTS_BROWSER`에 실행 파일 경로), Node.js 22 이상, Git Bash
- `pa login`을 마친 PC: 스크립트가 `%APPDATA%/personal-agent/config.json`의 서버 주소와 토큰을 읽는다(화면·로그에 내지 않음). Tailscale이 켜져 있어야 한다.
- 도구는 저장소 밖 임시 폴더에 설치하고 그 폴더를 `SHOTS_DEPS`로 준다.

  ```bash
  export SHOTS_DEPS="<임시 폴더>/shots-deps"
  npm install --prefix "$SHOTS_DEPS" --no-audit --no-fund playwright-core@1.66.1 @xterm/xterm@6.0.0
  ```

아래 명령은 저장소 루트에서 `S=.claude/skills/readme-screenshots/scripts`로 두고 실행한다.

## 웹 클라이언트

운영 서버가 내주는 웹은 그 서버의 버전이므로, 이 저장소의 `web/`을 로컬에서 띄우고 WebSocket만 서버로 넘긴다.

1. 프록시를 백그라운드로 띄운다: `node $S/proxy.mjs web 8099`
2. 캡처한다.

   ```bash
   node $S/web-shots.mjs http://127.0.0.1:8099/ <출력 폴더> \
     "readme-demo 폴더에 1부터 15까지 FizzBuzz를 출력하는 fizzbuzz.py를 만들어 줘" \
     "출력할 범위를 명령행 인자로 받을 수 있게 고쳐 줘"
   ```

   - 새 대화를 열고 요청을 차례로 보낸다. 승인 창마다 `approval-<턴>-<번호>.png`를, 끝나면 대화 전체가 보이게 높이를 맞춘 `chat.png`를 남긴다.
   - 승인은 `readme-demo/` 아래 `file_write`·`file_edit`만 하고 나머지는 거절한다.
   - 위 두 요청이면 두 번째 요청에서 파일을 통째로 덮어쓰려다 승인 창에 경고가 붙는다(`web-approval.png`).
   - 요청 대신 `--dry`를 주면 접속 전 화면만 찍는다(프록시·브라우저 확인용).
3. 프록시를 끈다.

## pa 터미널

pa는 stdin·stdout이 TTY일 때만 색과 입력 줄 편집을 쓴다. `pa-tty.mjs`가 파이프를 TTY로 표시해 pa를 돌리고, `pa-capture.mjs`가 화면 출력(ANSI)을 그대로 기록하고, `term-shot.mjs`가 그 기록을 xterm.js로 그려 찍는다.

1. 데모 프로젝트를 사용자 이름이 없는 경로에 새로 복사한다(pa가 `cart.js`를 고치므로 찍을 때마다 새로).

   ```bash
   rm -rf C:/Users/Public/cart-demo && cp -r .claude/skills/readme-screenshots/demo/cart-demo C:/Users/Public/cart-demo
   ```

2. 기록한다. 승인 질문에는 `npm test`·`node --test`와 `cart.js` 쓰기·수정만 `y`, 나머지는 `n`으로 답한다.

   ```bash
   node $S/pa-capture.mjs C:/Users/Public/cart-demo cli/bin/pa.js <출력 폴더>/pa-session.ansi "테스트가 실패해. 원인을 찾아서 고쳐 줘"
   ```

3. 그린다: `node $S/term-shot.mjs <출력 폴더>/pa-session.ansi <출력 폴더>/pa.png 100`
4. 데모 폴더를 지운다: `rm -rf C:/Users/Public/cart-demo`

## 올리기 전에 확인

- 이미지를 직접 열어 본다. 토큰, 서버 IP, 대화 목록, 사용자 이름이 든 경로가 보이지 않아야 한다.
- 스크립트 로그와 함께 대화가 기대대로 흘렀는지(오류, 거절, 엉뚱한 도구가 없는지) 본다.
- 고른 이미지를 `docs/images/`에 같은 이름으로 덮어쓰고, README의 설명 문장이 화면과 맞는지 본다.

## 서버에 남는 것

- 웹 대화 1개, CLI 대화 1개(`cart-demo`)
- 서버 작업 공간의 `readme-demo/` 파일

필요 없으면 지운다.

## 알아 둘 점

- 웹에 접속하면 바로 실제 대화 목록이 보인다. `web-shots.mjs`는 새 대화를 시작해 목록이 닫힌 뒤에만 찍는다.
- 한국어 Windows의 기본 고정폭 글꼴(굴림체)은 `\`를 `₩`로 그린다. `web-shots.mjs`는 캡처할 때만 `pre`를 Consolas로 바꾼다.
- 테스트 실패 출력에는 파일의 전체 경로가 나오고, 엠마가 그 경로를 답에 옮길 수 있다. 데모 폴더를 사용자 폴더 밑에 두지 않는다.
- pa에 글자와 Enter를 한 묶음으로 보내면 붙여넣기로 보고 줄바꿈을 `↵`로 바꾼다. `pa-capture.mjs`는 둘을 따로 보낸다.
- 승인 질문에 `[w]`·`[a]`로 답하지 않는다. `[w]`는 그 폴더의 항상 허용 목록에 저장되고, `[a]`는 그 뒤의 도구를 묻지 않고 실행한다.
- 웹 클라이언트와 pa는 답의 마크다운을 글자 그대로 보여 준다.
- 웹 화면 위쪽의 `모델 local`은 서버 `application.yml`의 `agent.models` 항목 이름이다(실제 모델은 `.env`의 `LLAMA_MODEL`).
- 터미널에서 한글은 칸 두 개를 차지하는데 글자는 그보다 좁아서, pa 화면의 한글은 글자 사이가 벌어져 보인다.
