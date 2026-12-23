import crypto from 'node:crypto';
import http from 'node:http';
import https from 'node:https';

/**
 * WebSocket 핸드셰이크만 시도해 연결 실패 원인을 구분한다.
 * (Node 내장 WebSocket은 실패 시 HTTP 상태를 알려주지 않음) 결과에 토큰은 넣지 않는다.
 */
export function probe(wsUrl, timeoutMs = 5000) {
  const u = new URL(wsUrl);
  const secure = u.protocol === 'wss:';
  const host = u.hostname.replace(/^\[|\]$/g, '');
  const port = Number(u.port || (secure ? 443 : 80));
  const where = `${u.hostname}:${port}`;
  return new Promise((resolve) => {
    let done = false;
    const finish = (r) => {
      if (done) return;
      done = true;
      resolve({ where, path: u.pathname, ...r });
    };
    const req = (secure ? https : http).request({
      host, port, path: `${u.pathname}${u.search}`, method: 'GET', timeout: timeoutMs,
      agent: false,   // 연결 재사용(keep-alive) 없이 매번 새 연결로 확인
      headers: {
        Connection: 'Upgrade',
        Upgrade: 'websocket',
        'Sec-WebSocket-Version': '13',
        'Sec-WebSocket-Key': crypto.randomBytes(16).toString('base64'),
      },
    });
    req.on('upgrade', (res, socket) => {
      socket.destroy();
      finish({ ok: true });
    });
    req.on('response', (res) => {
      res.resume();
      const reason = res.statusCode === 401 ? 'unauthorized' : res.statusCode === 404 ? 'not_found' : 'http';
      finish({ ok: false, reason, status: res.statusCode });
    });
    req.on('timeout', () => {
      req.destroy();
      finish({ ok: false, reason: 'timeout' });
    });
    req.on('error', (e) => {
      const reason = e.code === 'ECONNREFUSED' ? 'refused'
        : e.code === 'ENOTFOUND' || e.code === 'EAI_AGAIN' ? 'dns' : 'unreachable';
      finish({ ok: false, reason, code: e.code });
    });
    req.end();
  });
}

/** probe 결과 → 사용자 안내 문구. */
export function explain(r) {
  if (r.ok) return '서버 연결과 토큰 모두 정상입니다';
  switch (r.reason) {
    case 'unauthorized':
      return '토큰이 맞지 않습니다. "pa login"으로 서버 .env의 AGENT_ACCESS_TOKEN 값을 다시 입력하세요';
    case 'refused':
      // 서버까지는 닿았지만 그 주소·포트에서 받는 프로그램이 없음: 포트·주소가 틀렸거나 서버의 web(nginx)이 꺼져 있음
      return `${r.where}에서 연결을 거부했습니다. 서버까지는 닿았지만 이 주소·포트에서 받는 곳이 없습니다. `
        + '포트가 8088이고 주소가 서버의 Tailscale IP(100.으로 시작)인지 확인하세요. 맞다면 서버의 web 컨테이너가 꺼져 있는 것이니 '
        + '서버에서 docker compose ps로 확인하고 docker compose up -d로 다시 띄우세요';
    case 'dns':
      return `주소를 찾을 수 없습니다: ${r.where}`;
    case 'not_found':
      return `${r.where}에 ${r.path} 경로가 없습니다. 주소 끝이 /ws/agent인지 확인하세요`;
    case 'timeout':
    case 'unreachable':
      return `${r.where}에 연결할 수 없습니다. 이 PC에서 Tailscale이 켜져 있는지, 서버 주소가 맞는지 확인하세요`;
    default:
      return `서버가 예상하지 못한 응답을 했습니다 (HTTP ${r.status})`;
  }
}
