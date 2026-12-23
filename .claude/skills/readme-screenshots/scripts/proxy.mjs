// 이 저장소의 web/을 로컬에서 서빙하고, /ws/ 업그레이드는 pa 설정의 서버로 그대로 넘기는 캡처용 프록시.
// 사용: node proxy.mjs <web 폴더> [포트=8099]   (다른 서버면 SHOTS_UPSTREAM=host:port)
// 요청 URL에 토큰이 들어 있으므로 아무것도 기록하지 않는다.
import fs from 'node:fs';
import http from 'node:http';
import net from 'node:net';
import path from 'node:path';
import { paConfig } from './common.mjs';

const [webDir, port = '8099'] = process.argv.slice(2);
const upstream = process.env.SHOTS_UPSTREAM || paConfig().server.replace(/^\w+:\/\//, '').replace(/\/.*$/, '');
const [upHost, upPort = '8088'] = upstream.split(':');
const root = path.resolve(webDir);
const TYPES = { '.html': 'text/html; charset=utf-8', '.js': 'text/javascript; charset=utf-8', '.css': 'text/css; charset=utf-8' };

const server = http.createServer((req, res) => {
  const { pathname } = new URL(req.url, 'http://local');
  const file = path.resolve(root, pathname === '/' ? 'index.html' : '.' + pathname);
  if (!file.startsWith(root + path.sep) || !fs.existsSync(file)) {
    res.writeHead(404);
    res.end();
    return;
  }
  res.writeHead(200, { 'content-type': TYPES[path.extname(file)] || 'application/octet-stream', 'cache-control': 'no-store' });
  fs.createReadStream(file).pipe(res);
});

server.on('upgrade', (req, socket, head) => {
  if (!req.url.startsWith('/ws/')) {
    socket.destroy();
    return;
  }
  const up = net.connect(Number(upPort), upHost, () => {
    let raw = `${req.method} ${req.url} HTTP/1.1\r\n`;
    for (let i = 0; i < req.rawHeaders.length; i += 2) {
      const name = req.rawHeaders[i];
      raw += `${name}: ${name.toLowerCase() === 'host' ? `${upHost}:${upPort}` : req.rawHeaders[i + 1]}\r\n`;
    }
    up.write(raw + '\r\n');
    if (head.length) up.write(head);
    up.pipe(socket);
    socket.pipe(up);
  });
  up.on('error', () => socket.destroy());
  socket.on('error', () => up.destroy());
});

server.listen(Number(port), '127.0.0.1', () => console.log(`proxy ready http://127.0.0.1:${port}/`));
