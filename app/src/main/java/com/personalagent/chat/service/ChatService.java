package com.personalagent.chat.service;

import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import jakarta.persistence.EntityManager;
import jakarta.persistence.Query;
import jakarta.persistence.TypedQuery;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import com.personalagent.chat.dto.ChatListQuery;
import com.personalagent.chat.dto.ChatListResult;
import com.personalagent.chat.dto.ChatSummary;
import com.personalagent.chat.dto.DetailedHistoryItem;
import com.personalagent.chat.dto.HistoryItem;
import com.personalagent.chat.entity.Chat;
import com.personalagent.chat.entity.ChatMessage;
import com.personalagent.chat.repository.ChatMessageRepository;
import com.personalagent.chat.repository.ChatRepository;
import com.personalagent.chat.support.MessageJsonCodec;
import com.personalagent.common.exception.AgentException;
import com.personalagent.common.exception.ErrorCode;
import com.personalagent.common.support.TimeProvider;
import com.personalagent.model.dto.AgentMessage;
import com.personalagent.model.dto.Role;
import com.personalagent.orchestrator.service.ChatLocks;

/** 대화 생성·조회. */
@Service
public class ChatService {

    /** 이력 조회 최대 개수. */
    public static final int MAX_HISTORY = 50;
    /** 감독용 상세 이력 최대 개수. */
    public static final int MAX_DETAILED_HISTORY = 200;

    private final ChatRepository chatRepository;
    private final ChatMessageRepository chatMessageRepository;
    private final MessageJsonCodec codec;
    private final ChatLocks chatLocks;
    private final EntityManager entityManager;
    private final TimeProvider time;

    public ChatService(ChatRepository chatRepository, ChatMessageRepository chatMessageRepository,
                       MessageJsonCodec codec, ChatLocks chatLocks, EntityManager entityManager, TimeProvider time) {
        this.chatRepository = chatRepository;
        this.chatMessageRepository = chatMessageRepository;
        this.codec = codec;
        this.chatLocks = chatLocks;
        this.entityManager = entityManager;
        this.time = time;
    }

    /** 새 대화 생성. */
    @Transactional
    public Chat create(String userId) {
        return create(userId, null, null);
    }

    /** 새 대화 생성 (클라이언트 유형·작업 디렉터리 이름 기록). */
    @Transactional
    public Chat create(String userId, String clientType, String workspaceName) {
        return create(userId, clientType, workspaceName, null);
    }

    /** 새 대화 생성 (작업 디렉터리 식별 키 포함). */
    @Transactional
    public Chat create(String userId, String clientType, String workspaceName, String workspaceKey) {
        return chatRepository.save(new Chat(userId, time.nowLocal(), clientType, workspaceName, workspaceKey));
    }

    /** 제목을 정해 둔 대화 (예약 작업의 대화처럼 첫 메시지 전에 목록에 보여야 할 때). */
    public Chat createTitled(String userId, String clientType, String title) {
        Chat chat = new Chat(userId, time.nowLocal(), clientType, null, null);
        chat.setTitleIfAbsent(title);
        return chatRepository.save(chat);
    }

    /** 사용자 소유의 대화 조회. 없거나 다른 사용자의 대화면 CHAT_NOT_FOUND. */
    @Transactional(readOnly = true)
    public Chat get(Long chatId, String userId) {
        return chatRepository.findByPidAndUserId(chatId, userId)
                .orElseThrow(() -> new AgentException(ErrorCode.CHAT_NOT_FOUND));
    }

    /**
     * 사용자 대화 목록: 메시지가 있는 대화(제목 있음)만, 최근 활동순.
     * limit+1개를 읽어 hasMore를 판단하고, 메시지 수는 한 번의 GROUP BY로 구한다.
     */
    @Transactional(readOnly = true)
    public ChatListResult list(String userId, ChatListQuery q) {
        List<Long> matching = null;
        if (q.query() != null && !q.query().isBlank()) {
            matching = matchingChatIds(userId, q.query());
            if (matching.isEmpty()) {
                return new ChatListResult(List.of(), false);
            }
        }
        StringBuilder jpql = new StringBuilder("select c from Chat c where c.userId = :userId and c.title is not null");
        if (matching != null) {
            jpql.append(" and c.pid in :ids");
        }
        if (q.clientType() != null) {
            jpql.append(" and c.clientType = :clientType");
        }
        if (q.workspaceKey() != null) {
            jpql.append(" and c.workspaceKey = :workspaceKey");
        }
        jpql.append(" order by c.dtUp desc, c.pid desc");
        TypedQuery<Chat> query = entityManager.createQuery(jpql.toString(), Chat.class)
                .setParameter("userId", userId)
                .setFirstResult(q.offset())
                .setMaxResults(q.limit() + 1);
        if (q.clientType() != null) {
            query.setParameter("clientType", q.clientType());
        }
        if (q.workspaceKey() != null) {
            query.setParameter("workspaceKey", q.workspaceKey());
        }
        if (matching != null) {
            query.setParameter("ids", matching);
        }
        List<Chat> chats = query.getResultList();
        boolean hasMore = chats.size() > q.limit();
        if (hasMore) {
            chats = chats.subList(0, q.limit());
        }
        Map<Long, Long> counts = new HashMap<>();
        if (!chats.isEmpty()) {
            for (Object[] row : chatMessageRepository.countByMpids(chats.stream().map(Chat::getPid).toList())) {
                counts.put((Long) row[0], (Long) row[1]);
            }
        }
        List<ChatSummary> items = chats.stream().map(c -> new ChatSummary(c.getPid(), c.getTitle(), c.getClientType(),
                c.getWorkspaceName(), offset(c.getCreateDt()), offset(c.getDtUp()), counts.getOrDefault(c.getPid(), 0L),
                chatLocks.isLocked(c.getPid()))).toList();
        return new ChatListResult(items, hasMore);
    }

    /**
     * 대화의 최근 이력 (USER와 텍스트가 있는 ASSISTANT만, 시간순). 사용자 소유가 아니면 CHAT_NOT_FOUND.
     * 알림(NOTICE)은 화면에서 assistant 답처럼 보인다.
     */
    @Transactional(readOnly = true)
    public List<HistoryItem> history(Long chatId, String userId, int limit) {
        get(chatId, userId);
        int n = Math.max(1, Math.min(MAX_HISTORY, limit));
        List<HistoryItem> all = new ArrayList<>();
        for (ChatMessage m : chatMessageRepository.findByMpidOrderBySeqAsc(chatId)) {
            if (m.getRole() == Role.TOOL) {
                continue;
            }
            AgentMessage msg = codec.decode(m.getRole(), m.getJsonText());
            if (msg.text() != null && !msg.text().isBlank()) {
                Role role = m.getRole() == Role.NOTICE ? Role.ASSISTANT : m.getRole();
                all.add(new HistoryItem(role, msg.text(), offset(m.getCreateDt())));
            }
        }
        return List.copyOf(all.subList(Math.max(0, all.size() - n), all.size()));
    }

    /**
     * 감독용 이력 (MCP get_chat_history). includeTools면 도구 호출 인자와 TOOL 결과(maxResultChars에서 자름)까지,
     * 아니면 {@link #history}와 같이 USER와 텍스트가 있는 ASSISTANT만 최근 limit개(최대 200개)를 시간순으로 반환한다.
     */
    @Transactional(readOnly = true)
    public List<DetailedHistoryItem> detailedHistory(Long chatId, String userId, int limit, boolean includeTools,
                                                     int maxResultChars) {
        get(chatId, userId);
        int n = Math.max(1, Math.min(MAX_DETAILED_HISTORY, limit));
        List<DetailedHistoryItem> all = new ArrayList<>();
        for (ChatMessage m : chatMessageRepository.findByMpidOrderBySeqAsc(chatId)) {
            AgentMessage msg = codec.decode(m.getRole(), m.getJsonText());
            OffsetDateTime at = offset(m.getCreateDt());
            boolean hasText = msg.text() != null && !msg.text().isBlank();
            if (m.getRole() == Role.TOOL) {
                if (includeTools) {
                    String result = msg.result() == null ? "" : msg.result();
                    boolean cut = result.length() > maxResultChars;
                    all.add(new DetailedHistoryItem(Role.TOOL, null, List.of(), msg.toolCallId(), msg.toolName(),
                            cut ? result.substring(0, maxResultChars) : result, result.length(), cut, at));
                }
            } else if (hasText || (includeTools && !msg.toolCalls().isEmpty())) {
                Role role = m.getRole() == Role.NOTICE ? Role.ASSISTANT : m.getRole();   // 알림은 assistant 답처럼
                all.add(new DetailedHistoryItem(role, hasText ? msg.text() : null,
                        includeTools ? msg.toolCalls() : List.of(), null, null, null, 0, false, at));
            }
        }
        return List.copyOf(all.subList(Math.max(0, all.size() - n), all.size()));
    }

    private static OffsetDateTime offset(LocalDateTime t) {
        return t == null ? null : t.atZone(TimeProvider.ZONE).toOffsetDateTime();
    }

    // ---- 대화 검색 (docs/design/memory-skills-design.md 6장) ----

    /** 검색 결과 최대 개수. */
    public static final int MAX_SEARCH = 20;
    /** 검색어의 최대 낱말 수 (넘는 낱말은 쓰지 않음). */
    static final int MAX_TERMS = 5;
    private static final int SNIPPET_HALF = 100;
    private static final int MAX_MATCHING_CHATS = 500;
    /** 메시지 본문 (JSON의 text). 대소문자 구분 없이 비교한다. */
    private static final String MESSAGE_TEXT = "JSON_UNQUOTE(JSON_EXTRACT(m.json_text, '$.text'))";

    /** 검색 결과 하나: 그 메시지의 대화·순번·역할·시각과 첫 낱말 앞뒤. */
    public record SearchHit(Long chatId, String title, int seq, Role role, OffsetDateTime at, String snippet) {}

    /** 띄어쓰기로 나눈 낱말 (최대 MAX_TERMS개). */
    static List<String> terms(String query) {
        if (query == null || query.isBlank()) {
            return List.of();
        }
        return java.util.Arrays.stream(query.strip().split("\\s+")).limit(MAX_TERMS).toList();
    }

    /** LIKE의 % _ 와 이스케이프 문자(!)를 글자로. */
    static String likeEscape(String term) {
        return term.replace("!", "!!").replace("%", "!%").replace("_", "!_");
    }

    /** 사용자·엠마 메시지 중 낱말이 모두 든 것의 WHERE (파라미터 :userId, :t0…). */
    private static String matchWhere(int termCount) {
        StringBuilder sql = new StringBuilder(" FROM chat_message m JOIN chat c ON c.pid = m.mpid"
                + " WHERE c.user_id = :userId AND m.role IN ('USER', 'ASSISTANT')");
        for (int i = 0; i < termCount; i++) {
            sql.append(" AND ").append(MESSAGE_TEXT).append(" COLLATE utf8mb4_0900_ai_ci LIKE :t").append(i)
                    .append(" ESCAPE '!'");
        }
        return sql.toString();
    }

    private static void bindTerms(Query q, String userId, List<String> terms) {
        q.setParameter("userId", userId);
        for (int i = 0; i < terms.size(); i++) {
            q.setParameter("t" + i, "%" + likeEscape(terms.get(i)) + "%");
        }
    }

    /** 사용자·엠마 메시지 본문에 낱말이 모두 든 메시지 (최신순, 최대 MAX_SEARCH개). */
    @Transactional(readOnly = true)
    public List<SearchHit> search(String userId, String query, int limit) {
        List<String> terms = terms(query);
        if (terms.isEmpty()) {
            return List.of();
        }
        Query q = entityManager.createNativeQuery("SELECT m.mpid, c.title, m.seq, m.role, m.create_dt, " + MESSAGE_TEXT
                + matchWhere(terms.size()) + " ORDER BY m.create_dt DESC, m.pid DESC");
        bindTerms(q, userId, terms);
        q.setMaxResults(Math.max(1, Math.min(MAX_SEARCH, limit)));
        List<SearchHit> hits = new ArrayList<>();
        for (Object row : q.getResultList()) {
            Object[] r = (Object[]) row;
            String text = r[5] == null ? "" : r[5].toString();
            hits.add(new SearchHit(((Number) r[0]).longValue(), (String) r[1], ((Number) r[2]).intValue(),
                    Role.valueOf(r[3].toString()), offset(localDateTime(r[4])), snippet(text, terms.get(0))));
        }
        return hits;
    }

    /** 낱말이 모두 든 메시지가 있는 대화 (목록 거르기용). */
    private List<Long> matchingChatIds(String userId, String query) {
        List<String> terms = terms(query);
        Query q = entityManager.createNativeQuery("SELECT DISTINCT m.mpid" + matchWhere(terms.size()));
        bindTerms(q, userId, terms);
        q.setMaxResults(MAX_MATCHING_CHATS);
        return ((List<?>) q.getResultList()).stream().map(o -> ((Number) o).longValue()).toList();
    }

    private static LocalDateTime localDateTime(Object o) {
        if (o instanceof java.sql.Timestamp ts) {
            return ts.toLocalDateTime();
        }
        return o instanceof LocalDateTime t ? t : null;
    }

    /** 첫 낱말 앞뒤 SNIPPET_HALF자 (대소문자 구분 없이 찾음). */
    static String snippet(String text, String term) {
        String one = text.replaceAll("\\s+", " ").strip();
        int at = one.toLowerCase(java.util.Locale.ROOT).indexOf(term.toLowerCase(java.util.Locale.ROOT));
        if (at < 0) {
            at = 0;
        }
        int from = Math.max(0, at - SNIPPET_HALF);
        int to = Math.min(one.length(), at + term.length() + SNIPPET_HALF);
        return (from > 0 ? "…" : "") + one.substring(from, to) + (to < one.length() ? "…" : "");
    }

    /** 읽기 결과 하나: 사용자·엠마 메시지. */
    public record ReadItem(int seq, Role role, String text, OffsetDateTime at) {}

    /** chat_read의 최대 개수. */
    public static final int MAX_READ = 30;

    /**
     * 대화의 사용자·엠마 메시지 (알림은 엠마로). around가 있으면 그 순번 앞뒤 limit개, 없으면 최근 limit개 (시간순).
     * 사용자 소유가 아니면 CHAT_NOT_FOUND.
     */
    @Transactional(readOnly = true)
    public List<ReadItem> read(Long chatId, String userId, Integer around, int limit) {
        get(chatId, userId);
        int n = Math.max(1, Math.min(MAX_READ, limit));
        List<ReadItem> all = new ArrayList<>();
        for (ChatMessage m : chatMessageRepository.findByMpidOrderBySeqAsc(chatId)) {
            if (m.getRole() == Role.TOOL) {
                continue;
            }
            AgentMessage msg = codec.decode(m.getRole(), m.getJsonText());
            if (msg.text() == null || msg.text().isBlank()) {
                continue;
            }
            Role role = m.getRole() == Role.NOTICE ? Role.ASSISTANT : m.getRole();
            all.add(new ReadItem(m.getSeq(), role, msg.text(), offset(m.getCreateDt())));
        }
        if (around == null) {
            return List.copyOf(all.subList(Math.max(0, all.size() - n), all.size()));
        }
        int idx = all.size() - 1;
        for (int i = 0; i < all.size(); i++) {
            if (all.get(i).seq() >= around) {
                idx = i;
                break;
            }
        }
        int from = Math.max(0, idx - n / 2);
        int to = Math.min(all.size(), from + n);
        from = Math.max(0, to - n);
        return List.copyOf(all.subList(from, to));
    }
}
