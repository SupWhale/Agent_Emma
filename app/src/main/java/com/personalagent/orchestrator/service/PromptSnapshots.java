package com.personalagent.orchestrator.service;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import org.springframework.stereotype.Component;

import com.personalagent.config.AgentProperties;
import com.personalagent.host.dto.HostInfo;
import com.personalagent.host.service.HostRegistry;
import com.personalagent.memory.service.MemoryService;
import com.personalagent.orchestrator.dto.ClientInfo;
import com.personalagent.orchestrator.dto.SessionContext;
import com.personalagent.skill.dto.Skill;
import com.personalagent.skill.dto.SkillSource;
import com.personalagent.skill.service.SkillCatalog;

/**
 * 세션을 시작할 때 한 번 만들어 그 세션의 모든 요청에 같은 글자로 붙이는 기억·스킬 목록 (docs/design/memory-skills-design.md 3장).
 * 시스템 프롬프트가 세션 중에 바뀌지 않아야 llama-server의 프롬프트 캐시가 깨지지 않는다. 최근 MAX_SESSIONS개 세션까지 기억한다.
 */
@Component
public class PromptSnapshots {

    static final int MAX_SESSIONS = 300;
    /** 웹·서버 작업 공간 세션의 OS (서버 컨테이너). */
    static final String SERVER_OS = "linux";

    /** @param skills 이 세션에서 쓸 스킬 (skill_view가 찾는 곳) */
    public record Snapshot(String text, List<Skill> skills) {

        public Snapshot {
            skills = List.copyOf(skills);
        }

        public Optional<Skill> skill(String name) {
            return skills.stream().filter(s -> s.name().equals(name)).findFirst();
        }
    }

    private final Map<String, Snapshot> snapshots = new LinkedHashMap<>(16, 0.75f, true) {
        @Override
        protected boolean removeEldestEntry(Map.Entry<String, Snapshot> eldest) {
            return size() > MAX_SESSIONS;
        }
    };
    private final MemoryService memory;
    private final SkillCatalog catalog;
    private final HostRegistry hostRegistry;
    private final String userId;

    public PromptSnapshots(MemoryService memory, SkillCatalog catalog, HostRegistry hostRegistry, AgentProperties props) {
        this.memory = memory;
        this.catalog = catalog;
        this.hostRegistry = hostRegistry;
        this.userId = props.auth().userId();
    }

    /**
     * 세션을 시작할 때 만든다 (session.start, MCP 작업).
     *
     * @param projectSkills pa가 보낸 프로젝트 스킬 원문 (없으면 빈 목록)
     */
    public Snapshot start(String sessionId, ClientInfo client, List<SkillSource> projectSkills) {
        String memoryText = memory.snapshotText(userId);
        List<Skill> skills = SkillCatalog.merge(
                catalog.parse(projectSkills, SkillCatalog.PROJECT),
                catalog.parse(catalog.serverSources(), SkillCatalog.SERVER),
                client.isCli() || client.targetsHost() ? client.os() : SERVER_OS);
        String index = SkillCatalog.index(skills);
        String text = memoryText.isEmpty() || index.isEmpty() ? memoryText + index : memoryText + "\n" + index;
        Snapshot snapshot = new Snapshot(text.strip(), skills);
        synchronized (snapshots) {
            snapshots.put(sessionId, snapshot);
        }
        return snapshot;
    }

    /** 세션의 스냅샷. 없으면(서버 재시작 직후, MCP 작업의 첫 요청) 지금 만든다. 작업 호스트면 호스트가 보낸 스킬을 쓴다. */
    public Snapshot of(SessionContext ctx) {
        synchronized (snapshots) {
            Snapshot s = snapshots.get(ctx.sessionId());
            if (s != null) {
                return s;
            }
        }
        List<SkillSource> project = ctx.client().targetsHost()
                ? hostRegistry.find(ctx.client().host()).map(HostInfo::skills).orElse(List.of()) : List.of();
        return start(ctx.sessionId(), ctx.client(), project);
    }

    /** 이미 만든 스냅샷 (없으면 빈 값). */
    public Optional<Snapshot> find(String sessionId) {
        synchronized (snapshots) {
            return Optional.ofNullable(snapshots.get(sessionId));
        }
    }

    /** 세션 유형별 프롬프트 뒤에 스냅샷을 붙인다. */
    public static String withSnapshot(String prompt, Snapshot snapshot) {
        return snapshot.text().isEmpty() ? prompt : prompt.stripTrailing() + "\n\n" + snapshot.text() + "\n";
    }
}
