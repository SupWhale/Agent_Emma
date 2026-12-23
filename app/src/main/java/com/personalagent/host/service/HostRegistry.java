package com.personalagent.host.service;

import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Supplier;
import java.util.regex.Pattern;

import org.springframework.stereotype.Component;

import com.personalagent.common.exception.AgentException;
import com.personalagent.common.exception.ErrorCode;
import com.personalagent.host.dto.HostInfo;
import com.personalagent.orchestrator.dto.ClientInfo;
import com.personalagent.orchestrator.dto.SessionContext;

/**
 * 연결된 작업 호스트 목록 (설계서 mcp-host-design.md 4.2). 서버 1대라 메모리에만 둔다.
 * 같은 이름은 같은 작업 폴더(키)면 새 연결로 교체하고, 다른 폴더면 거절한다.
 * 작업 예약은 이름 기준이라 재연결해도 유지된다 (호스트당 작업 1개).
 */
@Component
public class HostRegistry {

    /** 호스트 이름: 1~40자, 문자·숫자·'.'·'_'·'-'. */
    public static final Pattern NAME = Pattern.compile("[\\p{L}\\p{N}._-]{1,40}");

    private final Map<String, HostInfo> hosts = new ConcurrentHashMap<>();
    private final Map<String, String> reservations = new ConcurrentHashMap<>();

    /**
     * 등록. 같은 이름·같은 키면 교체하고 이전 정보를 돌려준다.
     *
     * @throws AgentException CLIENT_NAME_TAKEN: 같은 이름이 다른 폴더에서 연결되어 있음
     */
    public synchronized Optional<HostInfo> register(HostInfo host) {
        HostInfo previous = hosts.get(host.name());
        if (previous != null && !Objects.equals(previous.workspaceKey(), host.workspaceKey())) {
            throw new AgentException(ErrorCode.CLIENT_NAME_TAKEN, "같은 이름의 클라이언트가 다른 폴더("
                    + previous.workspaceName() + ")에서 연결되어 있습니다: " + host.name() + ". --name으로 다른 이름을 지정하세요");
        }
        hosts.put(host.name(), host);
        return Optional.ofNullable(previous);
    }

    /** 연결 종료. 그 연결이 등록된 호스트면 제거한다 (교체된 이전 연결이면 아무것도 하지 않음). */
    public synchronized void unregister(String sessionId) {
        hosts.values().removeIf(h -> h.sessionId().equals(sessionId));
    }

    public Optional<HostInfo> find(String name) {
        return name == null ? Optional.empty() : Optional.ofNullable(hosts.get(name));
    }

    /** 이름순 목록. */
    public List<HostInfo> list() {
        return hosts.values().stream().sorted(Comparator.comparing(HostInfo::name)).toList();
    }

    /** 이 호스트에 작업을 예약한다. 이미 다른 작업이 있으면 false. */
    public boolean tryReserve(String name, String taskId) {
        String current = reservations.putIfAbsent(name, taskId);
        return current == null || current.equals(taskId);
    }

    /** 예약한 작업이 맞을 때만 해제한다. */
    public void release(String name, String taskId) {
        if (name != null) {
            reservations.remove(name, taskId);
        }
    }

    /**
     * 상태·진행 표시를 보낼 연결. 작업 호스트에서 실행하는 MCP 작업이면 그 호스트 연결(보낼 때마다 이름으로 찾음),
     * 아니면 세션 자신. MCP 작업(호스트 없음)은 연결이 없어 보내지 않는 것과 같다.
     */
    public Supplier<String> screenOf(SessionContext ctx) {
        ClientInfo client = ctx.client();
        if (client.targetsHost()) {
            return () -> find(client.host()).map(HostInfo::sessionId).orElse(ctx.sessionId());
        }
        return ctx::sessionId;
    }

    /** 상태 줄을 보여 줄 화면이 있는 세션인지 (웹·CLI, 작업 호스트에서 실행하는 MCP 작업). */
    public static boolean hasScreen(SessionContext ctx) {
        return !ctx.client().isMcp() || ctx.client().targetsHost();
    }

    /** 예약한 작업 id. */
    public Optional<String> reservedTask(String name) {
        return Optional.ofNullable(reservations.get(name));
    }
}
