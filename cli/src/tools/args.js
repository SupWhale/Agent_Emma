import { invalid } from './errors.js';

/** 필수 문자열 인자. */
export function requiredString(args, name) {
  const v = args[name];
  if (typeof v !== 'string') throw invalid(`${name}(문자열)가 필요합니다`);
  return v;
}

/** 선택 문자열 인자. */
export function optionalString(args, name, defaultValue) {
  const v = args[name];
  if (v === undefined || v === null) return defaultValue;
  if (typeof v !== 'string') throw invalid(`${name}는 문자열이어야 합니다`);
  return v;
}

/** 선택 불리언 인자. */
export function optionalBoolean(args, name, defaultValue) {
  const v = args[name];
  if (v === undefined || v === null) return defaultValue;
  if (typeof v !== 'boolean') throw invalid(`${name}는 true 또는 false여야 합니다`);
  return v;
}

/** 선택 양의 정수 인자. 없으면 undefined. */
export function optionalPositiveInt(args, name) {
  const v = args[name];
  if (v === undefined || v === null) return undefined;
  if (!Number.isInteger(v) || v < 1) throw invalid(`${name}는 1 이상의 정수여야 합니다`);
  return v;
}
