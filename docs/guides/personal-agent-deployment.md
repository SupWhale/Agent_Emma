# 개인 에이전트 배포 및 서버 초기 설정 가이드

> 상세 설계서(`personal-agent-detailed-design.md`)의 배포·서버 설정 내용을 따로 정리한 문서입니다.
> Dockerfile, docker-compose.yml, nginx.conf는 상세 설계서 17장을 따릅니다.

## 진행 순서

| 순서 | 작업 | 문서 위치 |
|---|---|---|
| 1 | 서버 사전 설치 및 GPU 인식 확인 | 2.1 |
| 2 | 배포 계정, 저장소, `.env`, 모델, `ssh_exec` 키 | 2.2 ~ 2.5 |
| 3 | 최초 수동 기동 및 브라우저 확인 | 2.6 |
| 4 | GitHub Actions용 배포 키 | 2.7 |
| 4-1 | 부팅 시 자동 시작 (systemd) | 2.8 |
| 5 | Tailscale 설정 | 3 |
| 6 | GitHub environment, secrets, 브랜치 보호 | 4 |
| 7 | 첫 자동 배포 (`production` 브랜치 생성) | 8 |
| 8 | 사용 시작, 기능 확인 | [사용 가이드](personal-agent-user-guide.md) |

---

## 1. 배포 개요

### 1.1 흐름

```mermaid
flowchart LR
    Dev["git push origin production"] --> GA["GitHub Actions"]
    GA --> Test["test job<br/>(Gradle test, Testcontainers)"]
    Test -->|성공| Deploy["deploy job"]
    Deploy -->|Tailscale VPN + SSH| Server["로컬 리눅스 서버"]
    Server --> Script["deploy.sh<br/>git 갱신 → CLI 묶음 → compose up --build<br/>→ 헬스 체크 → 실패 시 롤백"]
```

- `production` 브랜치에 push되면 테스트를 실행하고, 통과한 경우에만 배포합니다.
- 배포 job은 GitHub-hosted runner에서 실행되며, Tailscale로 서버가 있는 사설망에 접속한 뒤 SSH로 배포 스크립트를 실행합니다.
- 서버의 SSH 포트를 인터넷에 열지 않습니다. (공유기 포트 포워딩 불필요)

### 1.2 Self-hosted runner를 사용하지 않는 이유

GitHub는 self-hosted runner를 private 저장소에서만 사용할 것을 권장합니다. public 저장소에서는 포크의 Pull Request가 workflow를 통해 runner가 설치된 서버에서 코드를 실행할 수 있기 때문입니다. 포트폴리오용 public 저장소를 전제로, runner는 GitHub-hosted를 사용하고 서버 접근은 Tailscale + SSH로 제한합니다.

### 1.3 브랜치 전략

| 브랜치 | 용도 |
|---|---|
| `main` | 개발 |
| `production` | 배포. 이 브랜치에 push되면 자동 배포 |

```bash
git push origin main:production   # main의 현재 상태를 배포
```

- `production` 브랜치는 저장소 소유자만 push할 수 있도록 브랜치 보호 규칙을 설정합니다.

---

## 2. 서버 초기 설정 (1회, 수동)

각 명령 블록 위에 **어느 계정으로 실행하는지** 표시했습니다.

| 계정 | 용도 |
|---|---|
| 관리자 (sudo 가능한 본인 계정) | 패키지 설치, 계정·키·권한 설정 |
| `deploy` | `/opt/personal-agent` 안의 파일 작업, `docker compose`. sudo 권한 없음 |
| `agent` | 에이전트의 `ssh_exec` 도구가 접속하는 계정 (2.5) |

`deploy`로 전환: `sudo -iu deploy` → 작업 후 `exit`로 관리자 계정 복귀

### 2.1 사전 설치 (관리자)

Ubuntu 22.04 / 24.04 기준입니다.

```bash
# Docker Engine + Compose 플러그인, git
curl -fsSL https://get.docker.com | sudo sh
sudo apt-get install -y git

# NVIDIA 드라이버 (권장 버전 자동 설치) → 재부팅
sudo ubuntu-drivers install
sudo reboot
```

```bash
# NVIDIA Container Toolkit
curl -fsSL https://nvidia.github.io/libnvidia-container/gpgkey \
  | sudo gpg --dearmor -o /usr/share/keyrings/nvidia-container-toolkit-keyring.gpg
curl -s -L https://nvidia.github.io/libnvidia-container/stable/deb/nvidia-container-toolkit.list \
  | sed 's#deb https://#deb [signed-by=/usr/share/keyrings/nvidia-container-toolkit-keyring.gpg] https://#g' \
  | sudo tee /etc/apt/sources.list.d/nvidia-container-toolkit.list
sudo apt-get update && sudo apt-get install -y nvidia-container-toolkit
sudo nvidia-ctk runtime configure --runtime=docker
sudo systemctl restart docker
```

GPU 인식 확인:

```bash
# 두 그래픽카드(RTX 3060, GTX 1660)가 모두 표시되는지 확인
nvidia-smi

# 드라이버 오류 확인: "NVRM: Xid (PCI:...)" 형태의 줄이 없어야 정상
journalctl -b 0 -k | grep -iE "nvrm"

# 컨테이너에서 GPU가 보이는지 확인 (NVIDIA Container Toolkit 동작 확인)
sudo docker run --rm --gpus all ubuntu nvidia-smi
```

Tailscale 설치·등록은 3장에서 합니다.

### 2.2 배포 계정, 저장소 (관리자)

```bash
sudo useradd -m -s /bin/bash deploy
sudo usermod -aG docker deploy

sudo mkdir -p /opt/personal-agent
sudo chown deploy:deploy /opt/personal-agent
```

저장소가 private이므로 서버에 **읽기 전용 배포 키**를 만들어 GitHub에 등록한 뒤 SSH로 받습니다.

```bash
# (deploy) 배포 키 생성
sudo -iu deploy
mkdir -p ~/.ssh && chmod 700 ~/.ssh
ssh-keygen -t ed25519 -f ~/.ssh/github_deploy -N "" -C "personal-agent-server"
cat ~/.ssh/github_deploy.pub
# → GitHub 저장소 Settings → Deploy keys → Add deploy key (Allow write access 체크하지 않음)

cat >> ~/.ssh/config <<'EOF'
Host github.com
  IdentityFile ~/.ssh/github_deploy
  IdentitiesOnly yes
EOF
chmod 600 ~/.ssh/config
ssh-keyscan github.com >> ~/.ssh/known_hosts      # GitHub 문서의 SSH 지문과 대조 권장
git clone git@github.com:SupWhale/CodeAgent-Emma.git /opt/personal-agent
```

- 이미 https로 받아 둔 서버는 `git -C /opt/personal-agent remote set-url origin git@github.com:SupWhale/CodeAgent-Emma.git` 후 `git fetch origin`으로 확인합니다.

- 처음에는 `main`을 받습니다. `production` 브랜치는 7장(첫 배포)에서 만듭니다. (먼저 만들면 secrets가 없어 자동 배포가 실패함)
- 경로는 `/opt/personal-agent`로 고정합니다. `scripts/deploy.sh`가 이 경로와 Docker 네트워크 이름 `personal-agent_default`(디렉터리 이름에서 결정)를 전제로 합니다.

### 2.3 `.env` 작성 (`deploy`)

```bash
sudo -iu deploy
cd /opt/personal-agent
cp .env.example .env
chmod 600 .env
openssl rand -hex 32      # AGENT_ACCESS_TOKEN 값으로 사용 (브라우저 로그인 토큰)
openssl rand -hex 32      # MCP_ACCESS_TOKEN 값으로 사용 (다른 AI 에이전트용, 쓰지 않으면 비워 둠)
openssl rand -hex 16      # MYSQL_PASSWORD, MYSQL_ROOT_PASSWORD 값으로 각각 사용
vi .env
```

```dotenv
AGENT_ACCESS_TOKEN=<openssl rand -hex 32 결과>
MCP_ACCESS_TOKEN=<openssl rand -hex 32 결과, 웹 토큰과 다른 값>
AGENT_USER_ID=owner
ORCHESTRATOR_ID=orch-1

MYSQL_DATABASE=agent
MYSQL_USER=agent
MYSQL_PASSWORD=<랜덤값>
MYSQL_ROOT_PASSWORD=<랜덤값>

LLAMA_MODEL=gemma-4-26b-a4b
LLAMA_MODEL_FILE=gemma-4-26B-A4B-it-UD-Q4_K_M.gguf
LLAMA_CTX_SIZE=32768
LLAMA_EXTRA_ARGS=
LLAMA_STREAM=false
LLAMA_MAX_OUTPUT_TOKENS=8192
MODEL_IDLE_TIMEOUT=180s
MODEL_READ_TIMEOUT=300s
MODEL_MAX_CONCURRENT=1

SSH_HOME_HOST=<ssh_exec 대상 서버 IP, 2.5>
SSH_HOME_USER=agent

TZ=Asia/Seoul

WEB_BIND_ADDRESS=<서버 Tailscale IP>
```

- `LLAMA_MODEL_FILE`은 `models/`에 둔 GGUF 파일명과 같아야 합니다. 모델을 바꿀 때는 `LLAMA_MODEL`, `LLAMA_MODEL_FILE`만 수정합니다.
- MySQL 비밀번호는 최초 기동 때 DB에 저장되므로, 나중에 `.env`만 바꾸면 접속이 실패합니다.
- `LLAMA_CTX_SIZE`: 모델 컨텍스트 크기(토큰)입니다. llama 실행 옵션(`-c`)과 앱의 이력 예산이 같은 값을 씁니다. 늘리면 KV 캐시가 비례해 VRAM을 더 씁니다. 바꾼 뒤 `docker compose up -d`(llama·app 재생성) 후 `nvidia-smi`로 여유를 확인합니다. 모델이 학습한 길이(`docker compose logs llama | grep n_ctx_train`)를 넘기지 않습니다.
- `LLAMA_TEMPERATURE`, `LLAMA_TOP_P`, `LLAMA_TOP_K`: 샘플링 값입니다(기본 1.0 / 0.95 / 64, Gemma 4 권장값). 바꾼 뒤 `docker compose up -d app`으로 app만 다시 띄우면 됩니다.
- `LLAMA_EXTRA_ARGS`: llama-server 추가 옵션입니다. 예: KV 캐시 압축 `-ctk q8_0 -ctv q8_0`(메모리 약 절반, flash attention 필요). 비워 두어도 됩니다.
- 모델 호출 설정 (바꾼 뒤 `docker compose up -d app`, 설계: [model-streaming-design.md](../design/model-streaming-design.md))
  - `LLAMA_STREAM`: `true`면 응답을 만들어지는 대로 받습니다. 진행 상황과 답이 웹·CLI에 실시간으로 보이고, MCP `get_task`에 `progress`가 붙으며, 긴 응답도 시간 제한에 끊기지 않습니다. `false`(기본)는 응답이 끝날 때까지 기다립니다. 실제 모델로 충분히 확인하기 전까지 기본값은 `false`이고, 문제가 생기면 `false`로 되돌리면 됩니다.
  - `MODEL_READ_TIMEOUT`(`LLAMA_STREAM=false`일 때): 응답 하나를 기다리는 시간. 넘으면 `MODEL_TIMEOUT`이고 재시도하지 않습니다. 약 22 tok/s 기준 300초면 6천 토큰 남짓입니다.
  - `MODEL_IDLE_TIMEOUT`(`LLAMA_STREAM=true`일 때): 응답 조각 사이 최대 간격(첫 조각 전 입력 처리 포함). 응답 전체 시간은 제한하지 않습니다.
  - `LLAMA_MAX_OUTPUT_TOKENS`: 응답 하나의 최대 토큰. 넘으면 엠마에게 나눠서 하라고 한 번 되묻고, 또 넘으면 `MODEL_OUTPUT_LIMIT`. `LLAMA_CTX_SIZE × 0.4` 이하여야 앱이 시작됩니다(32768이면 13107).
  - `MODEL_MAX_CONCURRENT`: 동시에 보내는 모델 호출 수. llama-server의 `--parallel`(기본 1)과 같게 둡니다. 나머지 요청은 앱 안에서 기다리므로 기다리는 시간이 시간 제한에 걸리지 않습니다.
- `MCP_ACCESS_TOKEN`: Claude Code 같은 다른 AI 에이전트가 `/mcp`로 엠마에게 작업을 맡길 때 쓰는 토큰입니다. 비워 두면 MCP는 꺼집니다. 나중에 켜거나 바꿀 때는 값을 고친 뒤 `docker compose up -d app`으로 app만 다시 띄웁니다. 연결 방법은 [사용 가이드](personal-agent-user-guide.md) 8장.
- `WEB_BIND_ADDRESS`: 웹(8088)을 열 주소입니다. LAN에는 열지 않고 이 주소와 서버 내부(`127.0.0.1`)에만 바인딩합니다. 비어 있으면 `docker compose`가 실행되지 않습니다.
  - 값은 서버의 Tailscale IP입니다: `tailscale ip -4`
  - Tailscale 등록(3.2) 전에 처음 기동한다면 임시로 서버 LAN IP(`hostname -I`의 첫 번째 값)를 넣고, 3장을 마친 뒤 Tailscale IP로 바꾸고 `docker compose up -d`를 다시 실행합니다.

### 2.4 모델 파일 (`deploy`, 약 16.9GB)

```bash
cd /opt/personal-agent
wget -c -O models/gemma-4-26B-A4B-it-UD-Q4_K_M.gguf \
  https://huggingface.co/unsloth/gemma-4-26B-A4B-it-GGUF/resolve/main/gemma-4-26B-A4B-it-UD-Q4_K_M.gguf
```

`-c`는 끊긴 지점부터 이어받습니다. PC에서 받아 `scp`로 `models/`에 복사해도 됩니다.

### 2.5 `ssh_exec` 도구용 키와 대상 계정

에이전트가 SSH로 명령을 실행할 대상 서버와 계정을 준비합니다. 아래는 **이 서버 자신**을 대상으로, 권한이 제한된 전용 계정 `agent`를 쓰는 예입니다. (`hostname -I`로 서버 IP 확인)

```bash
# (deploy) 키 생성
cd /opt/personal-agent
ssh-keygen -t ed25519 -f secrets/ssh/id_ed25519 -N "" -C "personal-agent"
exit
```

```bash
# (관리자) 대상 계정 생성, 공개키 등록
sudo useradd -m -s /bin/bash agent
sudo -u agent mkdir -p /home/agent/.ssh
sudo cat /opt/personal-agent/secrets/ssh/id_ed25519.pub | sudo -u agent tee -a /home/agent/.ssh/authorized_keys
sudo chmod 700 /home/agent/.ssh && sudo chmod 600 /home/agent/.ssh/authorized_keys
```

```bash
# (deploy) 호스트 키 수집 후 접속 확인 — <서버IP>는 .env의 SSH_HOME_HOST와 같은 값
sudo -iu deploy
cd /opt/personal-agent
ssh-keyscan -H <서버IP> > secrets/ssh/known_hosts
ssh -i secrets/ssh/id_ed25519 -o UserKnownHostsFile=secrets/ssh/known_hosts \
    -o StrictHostKeyChecking=yes agent@<서버IP> hostname
```

- 마지막 명령이 비밀번호를 묻지 않고 서버 이름을 출력하면 정상입니다.
- `agent`를 `sudo`, `docker` 그룹에 넣지 않으면 에이전트가 실행하는 명령도 일반 사용자 권한으로 제한됩니다.
- 다른 서버를 대상으로 하면, 그 서버에 실제로 있는 계정으로 `ssh-copy-id -i secrets/ssh/id_ed25519.pub <계정>@<IP>`를 실행합니다. (`deploy` 계정에서 실행 시 먼저 `mkdir -p ~/.ssh && chmod 700 ~/.ssh`)

### 2.6 최초 수동 기동 (`deploy`)

```bash
cd /opt/personal-agent
bash scripts/pack-cli.sh              # PC의 pa가 받아 갈 CLI 묶음(dist/cli). compose up보다 먼저 (아래)
mkdir -p dist/app                     # 데스크톱 앱 설치 파일 자리(Actions가 채움). 역시 compose up보다 먼저
docker compose up -d --build
docker compose ps                     # 모든 서비스 Up, mysql·redis는 healthy
docker compose logs -f llama          # 모델 로딩 완료까지 확인 (Ctrl+C로 빠져나옴)
docker run --rm --network personal-agent_default curlimages/curl:8.11.1 \
  -fsS http://app:9000/actuator/health          # {"status":"UP"} 이면 정상
```

- `scripts/pack-cli.sh`를 먼저 실행하지 않고 `docker compose up`을 하면 Docker가 `dist/cli`를 root 소유로 만들어, 이후 배포의 묶음 만들기가 실패합니다. 그랬다면 `sudo chown -R deploy: dist`. `dist/app`도 같습니다(그러면 Actions의 `publish-desktop`이 올리지 못함).
- `http://<WEB_BIND_ADDRESS>:8088/cli/version.json`이 `{ "build": "…" }`를 보여 주면 PC의 `pa`가 서버에서 설치·자동 업데이트할 수 있습니다([CLI 자동 업데이트 설계서](../design/cli-auto-update-design.md)).

브라우저에서 `http://<WEB_BIND_ADDRESS>:8088` 접속 → 토큰 입력 → 시작 → 메시지 전송으로 동작을 확인합니다. 여기까지 되면 자동 배포 설정(2.7 이후)으로 넘어갑니다.

### 2.7 GitHub Actions용 배포 키 (관리자)

```bash
cd ~
ssh-keygen -t ed25519 -f deploy_key -N "" -C "github-actions-deploy"
sudo -u deploy mkdir -p /home/deploy/.ssh
cat deploy_key.pub | sudo -u deploy tee -a /home/deploy/.ssh/authorized_keys
sudo chmod 700 /home/deploy/.ssh && sudo chmod 600 /home/deploy/.ssh/authorized_keys
cat deploy_key        # 출력 전체 → GitHub secret DEPLOY_SSH_KEY (4.1)
```

GitHub에 등록한 뒤 서버의 키 파일을 삭제합니다: `rm ~/deploy_key ~/deploy_key.pub`

### 2.8 부팅 시 자동 시작 (관리자)

모든 컨테이너는 `restart: unless-stopped`라 비정상 종료되면 Docker가 다시 시작합니다. 다만 부팅 직후에는 Tailscale IP가 아직 없어 web이 바인딩에 실패할 수 있고, Docker는 부팅 시 시작에 실패한 컨테이너를 다시 시도하지 않을 수 있습니다. 그래서 systemd 유닛이 `.env`의 `WEB_BIND_ADDRESS`가 인터페이스에 생길 때까지(최대 5분) 기다린 뒤 `docker compose up -d`를 실행합니다(`scripts/boot-start.sh`).

```bash
sudo cp /opt/personal-agent/scripts/systemd/personal-agent.service /etc/systemd/system/
sudo systemctl daemon-reload
sudo systemctl enable --now personal-agent
systemctl status personal-agent --no-pager       # active (exited)이면 정상
```

- 확인: `sudo reboot` 후 `deploy` 계정에서 `cd /opt/personal-agent && docker compose ps`로 모든 서비스가 Up인지 봅니다. 부팅 기록은 **관리자 계정**에서 `sudo journalctl -u personal-agent -b --no-pager` (`deploy`는 시스템 로그 권한이 없어 `No entries`로 보임)
- 유닛 파일은 저장소의 `scripts/systemd/`에 있습니다. 내용이 바뀌면 위 `cp`와 `daemon-reload`를 다시 실행합니다(`boot-start.sh`는 배포 때 자동 갱신).
- Docker와 Tailscale 서비스가 부팅 시 켜지도록 되어 있어야 합니다: `systemctl is-enabled docker tailscaled` → 둘 다 `enabled`

---

## 3. Tailscale 설정

관리 콘솔: https://login.tailscale.com/admin
순서대로 진행합니다. 태그는 정책 파일에 정의·저장된 뒤에만 쓸 수 있습니다.

### 3.1 정책 파일에 태그와 접근 규칙 추가

1. 관리 콘솔 상단의 **Access controls** 탭을 엽니다. (정책 파일 JSON 편집기)
2. 기존 내용을 아래 기준으로 수정하고 **Save**를 누릅니다. 기존에 다른 규칙이 있다면 `tagOwners`와 두 번째 `acls` 규칙만 추가해도 됩니다.

```json
{
  "tagOwners": {
    "tag:ci": ["autogroup:admin"],
    "tag:server": ["autogroup:admin"]
  },
  "acls": [
    { "action": "accept", "src": ["autogroup:member"], "dst": ["*:*"] },
    { "action": "accept", "src": ["tag:ci"], "dst": ["tag:server:22"] }
  ]
}
```

- `tag:ci`(GitHub Actions 노드)는 `tag:server`의 22번 포트에만 접근할 수 있습니다.
- 첫 번째 규칙은 본인 기기들끼리의 기존 접근을 유지하기 위한 것입니다.

### 3.2 서버 등록 (서버에서, 관리자 계정)

```bash
curl -fsSL https://tailscale.com/install.sh | sh
sudo tailscale up            # 출력된 URL을 브라우저로 열어 로그인
tailscale status             # 서버가 목록에 보이면 등록 완료
```

- 태그 옵션(`--advertise-tags`) 없이 등록합니다. 태그는 다음 단계에서 콘솔로 붙입니다.
- 예전에 옵션을 붙여 실행한 적이 있어 `requires mentioning all non-default flags` 오류가 나면 `sudo tailscale up --reset`으로 실행합니다.

### 3.3 서버에 태그 부여, 키 만료 해제 (관리 콘솔)

1. **Machines** 탭 → 서버 행 맨 오른쪽 `⋯` → **Edit tags** → `tag:server` 추가 → **Save**
   - 목록에 `tag:server`가 없으면 3.1의 정책 파일이 저장되지 않은 것입니다.
2. 같은 `⋯` 메뉴에서 **Disable key expiry**를 선택합니다.
   - 콘솔에서 나중에 태그를 붙인 경우 키 만료가 자동으로 해제되지 않습니다. 해제하지 않으면 기본 180일 후 서버가 tailnet에서 끊겨 배포가 실패합니다.
3. 서버 행에 표시된 **Tailscale 이름**(예: `myserver`) 또는 `100.x.x.x` 주소를 확인합니다. → GitHub secret `DEPLOY_HOST`

### 3.4 GitHub Actions용 OAuth 클라이언트 생성 (관리 콘솔)

1. **Settings → Trust credentials** → **Credential** 버튼 → **OAuth** 선택
2. 스코프 목록에서 **Auth Keys**(`auth_keys`)의 **Write**를 선택하고, 태그로 **`tag:ci`**를 지정합니다.
3. **Generate credential** → 화면에 나온 **Client ID**와 **Client secret**을 복사합니다. (secret은 이 화면에서만 볼 수 있음)
   - Client ID → GitHub secret `TS_OAUTH_CLIENT_ID`
   - Client secret → GitHub secret `TS_OAUTH_SECRET`
4. **Done**

### 3.5 서버 호스트 키 수집 (`DEPLOY_KNOWN_HOSTS`)

tailnet에 연결된 PC(또는 서버 자신)에서 3.3에서 확인한 이름으로 실행합니다.

```bash
ssh-keyscan <DEPLOY_HOST>     # 예: ssh-keyscan myserver
```

출력된 줄 전체가 GitHub secret `DEPLOY_KNOWN_HOSTS` 값입니다. `DEPLOY_HOST`와 **같은 이름**으로 수집해야 합니다. (이름과 IP를 섞으면 `Host key verification failed`)

---

## 4. GitHub 설정

저장소: https://github.com/SupWhale/CodeAgent-Emma → **Settings**

### 4.1 Environment와 secrets

1. 왼쪽 메뉴 **Environments** → **New environment** → 이름 `production` → **Configure environment**
2. **Deployment branches and tags** → **Selected branches and tags** → **Add deployment branch or tag rule** → `production` 입력 후 추가
   - 다른 브랜치의 워크플로가 이 환경의 secrets를 쓰지 못하게 막습니다.
3. **Environment secrets** → **Add environment secret**으로 아래 6개를 등록합니다.

| Secret | 값 | 얻는 곳 |
|---|---|---|
| `TS_OAUTH_CLIENT_ID` | OAuth Client ID | 3.4 |
| `TS_OAUTH_SECRET` | OAuth Client secret | 3.4 |
| `DEPLOY_HOST` | 서버 Tailscale 이름 또는 100.x.x.x | 3.3 |
| `DEPLOY_USER` | `deploy` | 2.2 |
| `DEPLOY_SSH_KEY` | 배포 키 개인키 전체 (`-----BEGIN OPENSSH PRIVATE KEY-----`부터 `-----END ...-----`까지) | 2.7 |
| `DEPLOY_KNOWN_HOSTS` | `ssh-keyscan` 출력 전체 | 3.5 |

- 각 secret은 **Name**에 위 이름, **Value**에 값만 넣어 하나씩 등록합니다. JSON·따옴표 없이 텍스트 그대로 입력합니다.
- `DEPLOY_SSH_KEY`, `DEPLOY_KNOWN_HOSTS`처럼 여러 줄인 값은 터미널 출력을 줄바꿈 그대로 붙여 넣습니다. `DEPLOY_SSH_KEY`는 `.pub`이 아닌 개인키이며 `-----BEGIN`/`-----END` 줄까지 포함합니다.
- `DEPLOY_KNOWN_HOSTS`는 `ssh-keyscan` 출력에서 `#`으로 시작하는 주석 줄을 제외한 나머지(`<호스트> ssh-ed25519 AAAA...` 형태) 전부입니다.
- 등록한 값은 다시 볼 수 없습니다. 잘못 넣었으면 같은 이름으로 **Update**해 덮어씁니다.

### 4.2 `production` 브랜치 보호

1. 왼쪽 메뉴 **Rules → Rulesets** → **New ruleset** → **New branch ruleset**
2. Ruleset name: `production`, Enforcement status: **Active**
3. **Target branches** → **Add target** → **Include by pattern** → `production`
4. Branch rules에서 **Restrict deletions**, **Block force pushes**가 체크되어 있는지 확인 → **Create**

- 개인 계정 저장소는 협업자를 추가하지 않는 한 소유자만 push할 수 있으므로, push 권한은 이미 소유자로 제한됩니다.

---

## 5. 워크플로 (`.github/workflows/deploy.yml`)

```yaml
name: Deploy (production)

on:
  push:
    branches: [production]

concurrency:
  group: deploy-production
  cancel-in-progress: false

permissions:
  contents: read

jobs:
  test:
    runs-on: ubuntu-latest
    timeout-minutes: 20
    steps:
      - uses: actions/checkout@v5

      - uses: actions/setup-java@v5
        with:
          distribution: temurin
          java-version: '21'
          cache: gradle

      - name: Test
        working-directory: app
        run: ./gradlew test --no-daemon

      # 실패하면 테스트 보고서(앱 로그 포함)를 내려받을 수 있게 남긴다 (Actions 실행 화면의 Artifacts)
      - name: Upload test reports
        if: failure()
        uses: actions/upload-artifact@v6
        with:
          name: test-reports
          path: |
            app/build/reports/tests/test/
            app/build/test-results/test/
          retention-days: 7

  deploy:
    needs: test
    runs-on: ubuntu-latest
    environment: production
    timeout-minutes: 30
    steps:
      - uses: actions/checkout@v5

      - name: Connect to Tailscale
        uses: tailscale/github-action@v4
        with:
          oauth-client-id: ${{ secrets.TS_OAUTH_CLIENT_ID }}
          oauth-secret: ${{ secrets.TS_OAUTH_SECRET }}
          tags: tag:ci

      - name: Configure SSH
        env:
          DEPLOY_SSH_KEY: ${{ secrets.DEPLOY_SSH_KEY }}
          DEPLOY_KNOWN_HOSTS: ${{ secrets.DEPLOY_KNOWN_HOSTS }}
        run: |
          mkdir -p ~/.ssh
          # 복사 과정에서 섞인 CR(\r) 제거
          printf '%s\n' "$DEPLOY_SSH_KEY" | tr -d '\r' > ~/.ssh/deploy_key
          chmod 600 ~/.ssh/deploy_key
          printf '%s\n' "$DEPLOY_KNOWN_HOSTS" | tr -d '\r' > ~/.ssh/known_hosts
          if ! ssh-keygen -y -f ~/.ssh/deploy_key > /dev/null; then
            echo "::error::DEPLOY_SSH_KEY가 올바른 개인키가 아닙니다. -----BEGIN OPENSSH PRIVATE KEY----- 부터 -----END OPENSSH PRIVATE KEY----- 까지 전체를 넣었는지 확인하세요."
            exit 1
          fi

      - name: Deploy
        env:
          DEPLOY_HOST: ${{ secrets.DEPLOY_HOST }}
          DEPLOY_USER: ${{ secrets.DEPLOY_USER }}
        run: |
          ssh -i ~/.ssh/deploy_key -o BatchMode=yes \
            "$DEPLOY_USER@$DEPLOY_HOST" \
            "bash -s -- $GITHUB_SHA" < scripts/deploy.sh
```

- 배포 스크립트는 서버에 있는 파일이 아니라 **배포 대상 커밋의 `scripts/deploy.sh`를 SSH 표준 입력으로 전달**해 실행합니다. 서버에서 실행 중인 스크립트 파일이 git 갱신으로 바뀌는 문제를 피하기 위함입니다.
- `app/gradlew`는 실행 권한이 커밋되어 있어야 합니다. (`git update-index --chmod=+x app/gradlew`)
- 테스트가 실패하면 실패한 테스트의 메시지와 스택이 Actions 로그에 모두 나오고(`app/build.gradle`의 `testLogging`), 테스트 보고서는 실행 화면 아래 **Artifacts**의 `test-reports`(7일 보관)로 내려받을 수 있습니다.
- 이 워크플로는 앱(`app/`) 테스트만 돌립니다. CLI와 데스크톱 앱은 `main`에 push될 때 바뀐 경로에 따라 따로 돕니다: `cli-test.yml`(`cli/**`, Ubuntu·macOS·Windows × Node 22·24), `desktop-test.yml`(`desktop/**`·`cli/src/**`, Ubuntu·Windows × Node 24, Electron 없이 `node --test`). 배포를 막지는 않으므로 `production`에 올리기 전에 Actions에서 통과했는지 확인합니다.

### 5.1 데스크톱 앱 빌드·올리기 (`changes`·`desktop`·`publish-desktop`)

`deploy.yml`의 나머지 세 job이 Windows 데스크톱 앱 설치 파일을 만들어 서버의 `dist/app/`에 올립니다([설계서](../design/desktop-app-design.md) 3장).

| job | 실행 환경 | 하는 일 |
|---|---|---|
| `changes` | ubuntu | 이번 push에서 `desktop/`, `cli/src`, `cli/package.json`이 바뀌었는지. 처음 push이거나 이전 커밋을 찾을 수 없으면 바뀐 것으로 봄 |
| `desktop` | windows-latest, 바뀌었을 때만 | `desktop`에서 `npm ci` → `npm test` → `npm run dist -- "-c.extraMetadata.version=0.1.<run_number>"` → `release/`의 `Emma-Setup-0.1.<N>.exe`·`.blockmap`·`latest.yml`을 artifact `desktop`으로 |
| `publish-desktop` | ubuntu, `deploy`와 `desktop`이 모두 성공했을 때 | 배포와 같은 Tailscale·SSH secret으로 `/opt/personal-agent/dist/app/`에 설치 파일·blockmap → `Emma-Setup.exe`(고정 주소 복사본) → 마지막에 `latest.yml`. 최근 3개 버전만 남김 |

- 서버 배포는 앱 빌드를 기다리지 않습니다. 앱 빌드가 실패해도 서버는 배포되고, 앱은 이전 버전으로 남습니다. 서버 배포가 실패하면 앱도 올리지 않습니다.
- 앱 버전 `0.1.<run_number>`는 계속 커지므로 앱은 늘 "더 높은 버전"으로 업데이트합니다. 서버를 롤백해도 앱은 낮은 버전으로 내려가지 않습니다(필요하면 다음 배포로 맞춤).
- 앱은 로그인한 서버의 `/app/latest.yml`을 시작할 때와 6시간마다 확인해 백그라운드로 받고, `latest.yml`의 sha512로 받은 파일을 확인합니다. 코드 서명은 없습니다(사용 가이드 10.1).
- Windows 실행기는 Linux보다 Actions 사용 시간을 더 쓰므로 앱이나 CLI가 바뀐 배포에서만 빌드합니다(한 번에 약 5~10분).
- 확인: 배포 뒤 `http://<WEB_BIND_ADDRESS>:8088/app/latest.yml`에 새 `version`이 보이면 올라간 것입니다.

---

## 6. 배포 스크립트 (`scripts/deploy.sh`)

```bash
#!/usr/bin/env bash
set -euo pipefail

TARGET_SHA="${1:?배포할 커밋 SHA가 필요합니다}"
APP_DIR="/opt/personal-agent"
NETWORK="personal-agent_default"
HEALTH_URL="http://app:9000/actuator/health"
CURL_IMAGE="curlimages/curl:8.11.1"
HEALTH_RETRIES=30
HEALTH_INTERVAL=5

cd "$APP_DIR"

PREV_SHA="$(git rev-parse HEAD)"
echo "[deploy] ${PREV_SHA} -> ${TARGET_SHA}"

# nginx.conf는 바인드 마운트라 내용이 바뀌어도 web이 재생성되지 않으므로 설정을 다시 읽게 한다.
# web이 방금 재생성됐다면 nginx가 뜰 때까지 잠시 재시도한다
reload_web() {
    for _ in 1 2 3 4 5 6 7 8 9 10; do
        docker compose exec -T web nginx -s reload > /dev/null 2>&1 && return 0
        sleep 1
    done
    echo "[deploy] nginx reload failed"
    return 1
}

# PC의 pa가 받아 갈 CLI 묶음(dist/cli). docker compose up보다 먼저 만들어야 Docker가 폴더를 root 소유로 만들지 않는다.
# 스크립트가 없는 이전 커밋으로 롤백할 때는 건너뛴다
pack_cli() {
    [ ! -f scripts/pack-cli.sh ] || bash scripts/pack-cli.sh
}

# 데스크톱 앱 설치 파일을 둘 곳(dist/app, Actions의 publish-desktop이 채움). pack_cli처럼 compose up보다 먼저 만든다
app_dir() {
    mkdir -p dist/app
}

# if 조건 안에서 호출된 함수에는 set -e가 적용되지 않으므로 &&로 이어 어느 단계든 실패하면 실패를 반환한다
update_to() {
    git fetch --quiet origin production &&
    git reset --hard --quiet "$1" &&
    pack_cli &&
    app_dir &&
    docker compose up -d --build --remove-orphans &&
    reload_web
}

health_check() {
    for i in $(seq 1 "$HEALTH_RETRIES"); do
        if docker run --rm --network "$NETWORK" "$CURL_IMAGE" -fsS "$HEALTH_URL" > /dev/null 2>&1; then
            echo "[deploy] health check passed (${i}/${HEALTH_RETRIES})"
            return 0
        fi
        sleep "$HEALTH_INTERVAL"
    done
    return 1
}

# if 조건 안에서 실행해 빌드 실패도 set -e로 바로 종료되지 않고 롤백으로 넘어가도록 함
if update_to "$TARGET_SHA" && health_check; then
    docker image prune -f > /dev/null
    echo "[deploy] success: ${TARGET_SHA}"
    exit 0
fi

echo "[deploy] build or health check failed. recent app logs:"
docker compose logs --tail=100 app || true

echo "[deploy] rolling back to ${PREV_SHA}"
if update_to "$PREV_SHA" && health_check; then
    echo "[deploy] rollback succeeded"
else
    echo "[deploy] rollback failed"
fi
exit 1
```

- `docker compose up -d --build`는 변경된 서비스만 다시 생성합니다. llama, redis, mysql은 이미지·설정이 바뀌지 않으면 재시작되지 않으므로, 배포마다 모델을 다시 로드하지 않습니다.
- 헬스 체크는 app 포트를 외부에 노출하지 않고, 같은 Docker 네트워크에 일회성 curl 컨테이너를 띄워 `/actuator/health`를 확인합니다. (DB, Redis 연결 상태 포함)
- `.env`, `models/`, `secrets/`, `workspace/`, `logs/`, `dist/`는 git 관리 대상이 아니므로 `git reset --hard`의 영향을 받지 않습니다.
- `pack_cli`는 배포한 커밋의 `cli/`를 `dist/cli/pa.tgz`로 묶고 `version.json`에 CLI를 마지막으로 바꾼 커밋을 적습니다. web이 이를 `/cli/`로 내보내고, PC의 `pa`는 다음 실행에서 build가 다르면 백그라운드로 받습니다. 롤백하면 PC도 이전 버전을 받습니다([CLI 자동 업데이트 설계서](../design/cli-auto-update-design.md)).
- `app_dir`은 데스크톱 앱 설치 파일을 둘 `dist/app`을 만듭니다. 파일은 배포 스크립트가 아니라 Actions의 `publish-desktop`이 배포 뒤에 올리고(5.1), web이 `/app/`으로 내보냅니다. `git reset`의 영향을 받지 않으므로 롤백해도 그대로 남습니다.

---

## 7. 주의 사항

- **DB 마이그레이션 호환성**: 롤백은 코드만 이전 커밋으로 되돌리고 DB 스키마는 되돌리지 않습니다. Flyway 마이그레이션은 이전 버전 코드에서도 동작하도록 컬럼 추가 위주로 작성합니다. (컬럼 삭제·이름 변경은 별도 배포로 분리)
- **배포 계정 권한**: `docker` 그룹은 사실상 root 권한과 같습니다. 배포 키가 유출되면 서버 전체가 노출되므로, 키는 GitHub environment secret으로만 보관하고 Tailscale ACL로 접근 경로를 제한합니다.
- **llama 이미지 태그**: 태그를 고정하지 않으면 compose 설정 변경 시 새 이미지를 받아 모델 서버 동작이 바뀔 수 있습니다. (상세 설계서 17.2 참고)
- **서비스 완전히 내리기**: 컨테이너는 재시작 정책과 부팅 유닛 때문에 다시 올라옵니다. 오래 내려 둘 때는 `docker compose stop`과 함께 `sudo systemctl disable personal-agent`를 실행합니다(다시 켤 때는 `enable --now`).
- **웹 접속 범위**: 8088은 Tailscale IP와 `127.0.0.1`에만 열립니다. 집 LAN의 다른 기기에서 `http://<LAN IP>:8088`로는 접속되지 않으며, Tailscale을 켠 기기에서 `http://<Tailscale IP>:8088`로 접속합니다. 서버를 tailnet에서 지웠다 다시 등록해 Tailscale IP가 바뀌면 `.env`의 `WEB_BIND_ADDRESS`도 바꿔야 합니다(그대로 두면 다음 배포가 실패하고 롤백됨).

---

## 8. 첫 자동 배포

2~4장을 모두 마친 뒤 진행합니다.

```bash
# 로컬 PC에서: production 브랜치 생성 → 자동 배포 시작
git push origin main:production
```

```bash
# 서버(deploy)에서: 작업 트리를 production 기준으로 전환 (상태 확인용, 배포 동작에는 영향 없음)
cd /opt/personal-agent
git fetch origin
git checkout -B production origin/production
```

GitHub 저장소의 **Actions** 탭에서 `Deploy (production)` 실행이 test → deploy 모두 성공하면 완료입니다. 이후에는 `git push origin main:production`만 하면 테스트 → 배포 → 헬스 체크(실패 시 롤백)가 자동으로 진행됩니다.

| 증상 | 확인할 것 |
|---|---|
| deploy job의 Tailscale 단계 실패 | 3.4 OAuth 클라이언트에 `auth_keys` Write와 `tag:ci`가 지정됐는지, secret 값이 맞는지 |
| SSH 단계에서 멈추거나 `Connection timed out` | 서버에 `tag:server`가 붙어 있는지(3.3), 정책 파일의 `tag:ci → tag:server:22` 규칙(3.1) |
| `Host key verification failed` | `DEPLOY_KNOWN_HOSTS`를 `DEPLOY_HOST`와 같은 이름으로 수집했는지(3.5) |
| `Permission denied (publickey)` | `DEPLOY_SSH_KEY`가 개인키 전체인지, 서버 `/home/deploy/.ssh/authorized_keys`에 공개키가 있는지(2.7) |
| test job 실패 | Actions 로그의 실패 메시지(`FAILED` 아래 전체 내용), Artifacts의 `test-reports`. 같은 테스트가 로컬에서 통과하면 다시 실행(**Re-run failed jobs**)해 보고, 또 실패하면 보고서를 확인 |
| 헬스 체크 실패 후 롤백 | Actions 로그에 출력된 app 로그, 서버에서 `docker compose logs app` 또는 `logs/app.log`(9.1) |
| `WEB_BIND_ADDRESS` 오류 또는 `cannot assign requested address` | 서버 `.env`의 `WEB_BIND_ADDRESS`가 비었거나 현재 Tailscale IP(`tailscale ip -4`)와 다름 |
| `nginx reload failed` 후 롤백 | `docker/nginx.conf` 문법 오류. 서버에서 `docker compose logs web` |

---

## 9. 배포 후 사용

사용법과 처음 써보기(기능 확인)는 [사용 가이드](personal-agent-user-guide.md)를 봅니다.

### 9.1 앱 로그 보기

배포하면 app 컨테이너를 새로 만들기 때문에 `docker compose logs app`에는 **마지막 배포 이후의 로그만** 남습니다. 그 전 로그는 서버의 `/opt/personal-agent/logs/`에 파일로 남습니다.

| 파일 | 내용 |
|---|---|
| `logs/app.log` | 지금 쓰고 있는 로그 |
| `logs/app.log.<날짜>.<번호>.gz` | 20MB를 넘었거나 날짜가 바뀐 지난 로그 (압축) |

- 14일이 지난 파일은 지워지고, 지난 파일 전체가 1GB를 넘으면 오래된 것부터 지워집니다.
- 파일은 컨테이너의 root가 쓰므로 `deploy` 계정은 읽기만 합니다(지울 때는 `sudo`).

```bash
cd /opt/personal-agent
tail -f logs/app.log                                   # 실시간
grep "claims a change" logs/app.log                     # 지금 파일에서 찾기
zgrep -h "claims a change" logs/app.log.*.gz            # 지난 파일에서 찾기
```
