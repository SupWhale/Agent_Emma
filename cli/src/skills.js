import fs from 'node:fs';
import path from 'node:path';

/** 프로젝트 스킬 폴더 (작업 폴더 기준). */
export const SKILLS_DIR = '.agents/skills';
export const MAX_SKILLS = 50;
export const MAX_SKILL_BYTES = 32 * 1024;
export const MAX_TOTAL_BYTES = 256 * 1024;

/**
 * 프로젝트의 .agents/skills/<이름>/SKILL.md 원문 (docs/design/memory-skills-design.md 5.2). 해석은 서버가 한다.
 * 폴더 이름순으로 최대 MAX_SKILLS개, 하나 32KB, 합계 256KB까지. 읽을 수 없는 것은 건너뛴다.
 * 결과: [{ dir, content }]
 */
export function loadSkills(root) {
  const base = path.join(root, SKILLS_DIR);
  let dirs;
  try {
    dirs = fs.readdirSync(base, { withFileTypes: true }).filter((d) => d.isDirectory()).map((d) => d.name).sort();
  } catch {
    return [];
  }
  const out = [];
  let total = 0;
  for (const dir of dirs) {
    if (out.length >= MAX_SKILLS) break;
    const file = path.join(base, dir, 'SKILL.md');
    try {
      const st = fs.statSync(file);
      if (!st.isFile() || st.size > MAX_SKILL_BYTES || total + st.size > MAX_TOTAL_BYTES) continue;
      out.push({ dir, content: fs.readFileSync(file, 'utf8') });
      total += st.size;
    } catch {
      // SKILL.md가 없는 폴더
    }
  }
  return out;
}
