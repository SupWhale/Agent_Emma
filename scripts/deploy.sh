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
