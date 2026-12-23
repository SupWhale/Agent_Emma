#!/usr/bin/env bash
# 서버 부팅 시 systemd(personal-agent.service)가 실행한다.
# web은 .env의 WEB_BIND_ADDRESS(서버 Tailscale IP)에 바인딩하므로, 그 주소가 네트워크 인터페이스에
# 생길 때까지 기다린 뒤 전체를 올린다. 부팅 중 Docker가 시작하지 못한 컨테이너(web 등)도 여기서 시작된다.
set -euo pipefail

APP_DIR="${APP_DIR:-/opt/personal-agent}"
WAIT_SECONDS="${WAIT_SECONDS:-300}"

cd "$APP_DIR"

# 따옴표, 줄 끝 주석, CR(Windows 줄바꿈)을 제거하고 마지막 값을 사용
ADDR="$(sed -n 's/^WEB_BIND_ADDRESS=//p' .env | tail -n 1 | sed 's/[[:space:]]*#.*$//' | tr -d "\"' \r")"
if [ -z "$ADDR" ]; then
    echo "[boot] .env에 WEB_BIND_ADDRESS가 없습니다" >&2
    exit 1
fi

for ((waited = 0; waited < WAIT_SECONDS; waited += 2)); do
    if ip -4 -o addr show | grep -qF " inet ${ADDR}/"; then
        echo "[boot] ${ADDR} 확인 (${waited}s), docker compose up"
        exec docker compose up -d
    fi
    sleep 2
done

echo "[boot] ${WAIT_SECONDS}초 동안 ${ADDR}가 나타나지 않았습니다 (Tailscale 연결 확인)" >&2
exit 1
