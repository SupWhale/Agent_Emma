/** 도구 오류. code는 서버 ToolErrors와 같은 코드(PATH_NOT_ALLOWED 등)를 쓴다. */
export class ToolError extends Error {
  constructor(code, message) {
    super(message);
    this.code = code;
  }
}

/** 인자 검증 실패. */
export function invalid(message) {
  return new ToolError('INVALID_ARGUMENTS', message);
}
