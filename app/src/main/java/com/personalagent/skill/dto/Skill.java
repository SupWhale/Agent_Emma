package com.personalagent.skill.dto;

import java.util.List;

/**
 * 해석한 스킬 (docs/design/memory-skills-design.md 5장).
 *
 * @param origin   "프로젝트"(PC) 또는 "서버"
 * @param location 작업 폴더 기준 위치 (예: .agents/skills/deploy)
 * @param os       쓸 수 있는 OS (windows·macos·linux). 비었으면 모두
 */
public record Skill(String name, String description, String body, String origin, String location, List<String> os) {

    public Skill {
        os = os == null ? List.of() : List.copyOf(os);
    }
}
