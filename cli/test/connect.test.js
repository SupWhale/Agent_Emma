import assert from 'node:assert/strict';
import http from 'node:http';
import { test } from 'node:test';
import { explain, probe } from '../src/connect.js';

function fakeServer() {
  const server = http.createServer((req, res) => {
    res.writeHead(404);
    res.end();
  });
  server.on('upgrade', (req, socket) => {
    const u = new URL(req.url, 'http://x');
    if (u.pathname !== '/ws/agent') socket.end('HTTP/1.1 404 Not Found\r\nContent-Length: 0\r\n\r\n');
    else if (u.searchParams.get('token') !== 'good') socket.end('HTTP/1.1 401 Unauthorized\r\nContent-Length: 0\r\n\r\n');
    else socket.end('HTTP/1.1 101 Switching Protocols\r\nUpgrade: websocket\r\nConnection: Upgrade\r\n\r\n');
  });
  return new Promise((resolve) => server.listen(0, '127.0.0.1', () => resolve(server)));
}

test('연결 진단: 정상·토큰 오류·경로 오류·포트 거부를 구분', async () => {
  const server = await fakeServer();
  const port = server.address().port;
  try {
    const ok = await probe(`ws://127.0.0.1:${port}/ws/agent?token=good`);
    assert.equal(ok.ok, true);

    const bad = await probe(`ws://127.0.0.1:${port}/ws/agent?token=bad`);
    assert.equal(bad.reason, 'unauthorized');
    assert.match(explain(bad), /토큰이 맞지 않습니다/);
    assert.doesNotMatch(explain(bad), /bad/);   // 토큰 미노출

    const path = await probe(`ws://127.0.0.1:${port}/other?token=good`);
    assert.equal(path.reason, 'not_found');
  } finally {
    await new Promise((r) => server.close(r));
  }
  const refused = await probe(`ws://127.0.0.1:${port}/ws/agent?token=good`);
  assert.equal(refused.reason, 'refused');
  assert.match(explain(refused), /포트가 8088/);
  assert.match(explain(refused), /docker compose ps/);
});
