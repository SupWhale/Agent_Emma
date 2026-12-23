// 렌더러에 window.emma만 노출한다 (docs/design/desktop-app-design.md 5장). 샌드박스 preload라 CommonJS.
// 정해진 기능만 메인 프로세스에 부탁하고, 도구 실행·서버 연결·토큰은 렌더러에 주지 않는다.
const { contextBridge, ipcRenderer } = require('electron');

/** 메인 프로세스의 결과 {ok, value | error}를 값 또는 Error로 푼다. */
async function call(method, ...args) {
  const r = await ipcRenderer.invoke('emma', method, ...args);
  if (!r || !r.ok) throw new Error(r?.error || '요청을 처리하지 못했습니다');
  return r.value;
}

contextBridge.exposeInMainWorld('emma', {
  state: () => call('state'),
  login: (server, token) => call('login', server, token),
  openFolder: () => call('openFolder'),
  openRecent: (folder) => call('openRecent', folder),
  forgetRecent: (folder) => call('forgetRecent', folder),
  newWindow: () => call('newWindow'),
  send: (text) => call('send', text),
  cancel: () => call('cancel'),
  answer: (id, value) => call('answer', id, value),
  setMode: (mode) => call('setMode', mode),
  newChat: () => call('newChat'),
  resume: (chatId) => call('resume', chatId),
  listChats: (options) => call('listChats', options),
  reconnect: () => call('reconnect'),
  openLink: (url) => call('openLink', url),
  copy: (text) => call('copy', text),
  restart: () => call('restart'),
  onEvent: (callback) => {
    ipcRenderer.on('emma:event', (_event, payload) => callback(payload));
  },
});
