/** 작업 호스트(pa host) 도우미. */

export const HOST_APPROVALS = ['caller', 'local'];

/** 호스트 이름 규칙 (서버와 같음): 1~40자, 문자·숫자·'.'·'_'·'-'. */
export const HOST_NAME = /^[\p{L}\p{N}._-]{1,40}$/u;

/**
 * 기본 이름: <컴퓨터 이름>-<폴더 이름>. 허용 문자 외는 '-'로 바꾸고 40자까지.
 * 길이는 서버(Java 정규식)와 같이 글자(코드 포인트) 단위로 센다. slice는 UTF-16 단위라
 * 확장 영역 글자(예: 𠀀)가 경계에 걸리면 반쪽 문자가 남아 서버가 거절한다.
 */
export function defaultHostName(hostname, folder) {
  const raw = `${String(hostname ?? '').split('.')[0]}-${folder ?? ''}`;
  const cleaned = raw.replace(/[^\p{L}\p{N}._-]+/gu, '-').replace(/-{2,}/g, '-').replace(/^-+|-+$/g, '');
  const name = Array.from(cleaned).slice(0, 40).join('').replace(/-+$/, '');
  return name || 'pa-host';
}
