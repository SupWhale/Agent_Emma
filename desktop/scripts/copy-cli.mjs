// ../cli/src → app/cli/ (docs/design/desktop-app-design.md 2.2). electron-builder는 앱 폴더 밖 파일을 설치본에 넣지 않으므로
// 개발 실행·테스트·설치본이 같은 경로를 쓰도록 실행 전에 항상 복사한다. 지운 파일이 남지 않게 먼저 비운다.
import fs from 'node:fs';
import { fileURLToPath } from 'node:url';

const src = fileURLToPath(new URL('../../cli/src/', import.meta.url));
const dest = fileURLToPath(new URL('../app/cli/', import.meta.url));

if (!fs.existsSync(src)) {
  console.error(`copy-cli: ${src}가 없습니다 (저장소의 desktop/ 안에서 실행하세요)`);
  process.exit(1);
}
fs.rmSync(dest, { recursive: true, force: true });
fs.cpSync(src, dest, { recursive: true });
