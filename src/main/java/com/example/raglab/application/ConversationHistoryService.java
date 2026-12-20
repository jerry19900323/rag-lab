package com.example.raglab.application;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Service;
import tools.jackson.databind.json.JsonMapper;

/** Stores a bounded conversation history for each authenticated user. */
@Service
public class ConversationHistoryService {
    private static final String KEY_PREFIX = "rag:chat:history:";
    private static final String ARCHIVE_PREFIX = "rag:chat:archive:";
    private static final String CONVERSATION_PREFIX = "rag:chat:conversation:";
    private static final String PREVIEW_PREFIX = "rag:chat:conversation-preview:";
    private static final String INDEX_PREFIX = "rag:chat:conversation-index:";
    private final StringRedisTemplate redis;
    private final JsonMapper json = new JsonMapper();
    private final int maxTurns;
    private final Duration ttl;

    public ConversationHistoryService(StringRedisTemplate redis,
            @Value("${rag.chat.history-max-turns:10}") int maxTurns,
            @Value("${rag.chat.history-ttl:24h}") Duration ttl) {
        if (maxTurns < 1 || maxTurns > 100) throw new IllegalArgumentException("history-max-turns must be 1 to 100");
        if (ttl.isNegative() || ttl.isZero()) throw new IllegalArgumentException("history-ttl must be positive");
        this.redis = redis;
        this.maxTurns = maxTurns;
        this.ttl = ttl;
    }

    public List<Turn> recent(long userId) {
        return recent(userId, null);
    }

    public List<Turn> recent(long userId, String conversationId) {
        validate(userId, conversationId);
        List<String> values = redis.opsForList().range(key(userId, conversationId), -maxTurns, -1);
        return values == null ? List.of() : values.stream()
                .map(value -> json.readValue(value, Turn.class)).toList();
    }

    public void append(long userId, String question, String answer) {
        append(userId, null, question, answer);
    }

    public void append(long userId, String conversationId, String question, String answer) {
        append(userId, conversationId, question, answer, List.of());
    }

    public void append(long userId, String conversationId, String question, String answer,
            List<ChunkSearchHit> sources) {
        append(userId, conversationId, null, question, answer, sources);
    }

    public void append(long userId, String conversationId, String requestId, String question, String answer,
            List<ChunkSearchHit> sources) {
        validate(userId, conversationId);
        String key = key(userId, conversationId);
        List<HistoricalSource> citations = new java.util.ArrayList<>();
        if (sources != null) for (int index = 0; index < sources.size(); index++)
            citations.add(new HistoricalSource(index + 1, true, null, sources.get(index)));
        String archive = archiveKey(userId, conversationId);
        Long archiveSize = redis.opsForList().size(archive);
        if (archiveSize == null || archiveSize == 0) {
            List<String> retained = redis.opsForList().range(key, 0, -1);
            if (retained != null && !retained.isEmpty()) redis.opsForList().rightPushAll(archive, retained);
        }
        Long archivePosition = redis.opsForList().size(archive);
        long turnIndex = archivePosition == null ? 1 : archivePosition + 1;
        String value = json.writeValueAsString(new Turn(question, answer, citations, true,
                UUID.randomUUID().toString(), requestId, Instant.now().toString(), turnIndex));
        redis.opsForList().rightPush(key, value);
        redis.opsForList().trim(key, -maxTurns, -1);
        redis.expire(key, ttl);
        redis.opsForList().rightPush(archive, value);
        redis.expire(archive, ttl);
        if (requestId != null && conversationId != null) {
            redis.opsForValue().set(turnIndexKey(userId, conversationId, requestId), String.valueOf(turnIndex - 1), ttl);
            redis.opsForSet().add(turnIndexSetKey(userId, conversationId), requestId);
            redis.expire(turnIndexSetKey(userId, conversationId), ttl);
        }
        if (conversationId != null) {
            redis.opsForValue().set(metaKey(userId, conversationId), Instant.now().toString(), ttl);
            String previewKey = previewKey(userId, conversationId);
            ConversationPreview previous = conversationPreview(userId, conversationId);
            String title = previous == null || previous.title() == null
                    ? preview(question, 80) : previous.title();
            redis.opsForValue().set(previewKey,
                    json.writeValueAsString(new ConversationPreview(title, preview(question, 160))), ttl);
            redis.expire(INDEX_PREFIX + userId, ttl);
        }
    }

    public ConversationView create(long userId) {
        String id = UUID.randomUUID().toString();
        String now = Instant.now().toString();
        redis.opsForValue().set(metaKey(userId, id), now, ttl);
        redis.opsForSet().add(INDEX_PREFIX + userId, id);
        redis.expire(INDEX_PREFIX + userId, ttl);
        return new ConversationView(id, now);
    }

    public List<ConversationView> list(long userId) {
        var ids = redis.opsForSet().members(INDEX_PREFIX + userId);
        if (ids == null) return List.of();
        return ids.stream().map(id -> {
                    String updatedAt = redis.opsForValue().get(metaKey(userId, id));
                    if (updatedAt == null) return new ConversationView(id, null);
                    ConversationPreview preview = conversationPreview(userId, id);
                    return new ConversationView(id, updatedAt,
                            preview == null ? null : preview.title(),
                            preview == null ? null : preview.lastQuestion());
                })
                .filter(view -> view.updatedAt() != null)
                .sorted((left, right) -> {
                    int byUpdate = right.updatedAt().compareTo(left.updatedAt());
                    return byUpdate != 0 ? byUpdate
                            : left.conversationId().compareTo(right.conversationId());
                })
                .toList();
    }

    public PagedResult<ConversationView> pageConversations(long userId, int page, int size) {
        validatePage(page, size);
        List<ConversationView> conversations = list(userId);
        long start = (long) page * size;
        if (start >= conversations.size())
            return PagedResult.of(List.of(), page, size, conversations.size());
        return PagedResult.of(conversations.subList((int) start,
                (int) Math.min(conversations.size(), start + size)), page, size, conversations.size());
    }

    public void delete(long userId, String conversationId) {
        validate(userId, conversationId);
        var requestIds = redis.opsForSet().members(turnIndexSetKey(userId, conversationId));
        if (requestIds != null) for (String requestId : requestIds)
            redis.delete(turnIndexKey(userId, conversationId, requestId));
        redis.delete(turnIndexSetKey(userId, conversationId));
        redis.delete(key(userId, conversationId));
        redis.delete(archiveKey(userId, conversationId));
        redis.delete(metaKey(userId, conversationId));
        redis.delete(previewKey(userId, conversationId));
        redis.opsForSet().remove(INDEX_PREFIX + userId, conversationId);
    }

    public Turn findByRequestId(long userId, String conversationId, String requestId) {
        validate(userId, conversationId);
        if (requestId == null || requestId.isBlank()) return null;
        String position = redis.opsForValue().get(turnIndexKey(userId, conversationId, requestId));
        if (position == null) return null;
        String value;
        try { value = redis.opsForList().index(archiveKey(userId, conversationId), Long.parseLong(position)); }
        catch (NumberFormatException invalid) { return null; }
        if (value == null) return null;
        Turn turn = json.readValue(value, Turn.class);
        return requestId.equals(turn.requestId()) ? turn : null;
    }

    public List<Turn> findContinuousTurns(long userId, String conversationId, List<String> requestIds) {
        validate(userId, conversationId);
        if (requestIds == null || requestIds.isEmpty()) return List.of();
        List<Turn> turns = requestIds.stream().map(id -> findByRequestId(userId, conversationId, id)).toList();
        if (turns.stream().anyMatch(java.util.Objects::isNull)) return List.of();
        List<Long> positions = turns.stream().map(Turn::turnIndex).toList();
        for (int i = 1; i < positions.size(); i++)
            if (positions.get(i) == null || positions.get(i - 1) == null
                    || positions.get(i) != positions.get(i - 1) + 1) return List.of();
        return turns;
    }

    public List<Turn> availableStableTurns(long userId, String conversationId) {
        validate(userId, conversationId);
        var requestIds = redis.opsForSet().members(turnIndexSetKey(userId, conversationId));
        if (requestIds == null || requestIds.isEmpty()) return List.of();
        List<Turn> turns = requestIds.stream().map(id -> findByRequestId(userId, conversationId, id))
                .filter(java.util.Objects::nonNull).sorted(java.util.Comparator.comparing(Turn::turnIndex,
                        java.util.Comparator.nullsLast(Long::compareTo))).toList();
        return turns;
    }

    private void validate(long userId, String conversationId) {
        if (conversationId != null && !Boolean.TRUE.equals(redis.hasKey(metaKey(userId, conversationId)))) {
            throw new IllegalArgumentException("conversationId is not found for the current user");
        }
    }

    private String key(long userId, String conversationId) {
        return KEY_PREFIX + userId + (conversationId == null ? "" : ":" + conversationId);
    }

    public long totalTurns(long userId, String conversationId) {
        validate(userId, conversationId);
        Long archiveSize = redis.opsForList().size(archiveKey(userId, conversationId));
        if (archiveSize != null && archiveSize > 0) return archiveSize;
        Long recentSize = redis.opsForList().size(key(userId, conversationId));
        return recentSize == null ? 0 : recentSize;
    }

    public PagedResult<Turn> page(long userId, String conversationId, int page, int size) {
        return page(userId, conversationId, page, size, false);
    }

    public PagedResult<Turn> page(long userId, String conversationId, int page, int size,
            boolean newestFirst) {
        validatePage(page, size);
        long total = totalTurns(userId, conversationId);
        String archive = archiveKey(userId, conversationId);
        Long archiveSize = redis.opsForList().size(archive);
        String source = archiveSize != null && archiveSize > 0 ? archive : key(userId, conversationId);
        long start = (long) page * size;
        if (start >= total) return PagedResult.of(List.of(), page, size, total);
        long rangeStart = newestFirst ? Math.max(0, total - start - size) : start;
        long rangeEnd = newestFirst ? total - start - 1 : Math.min(total - 1, start + size - 1);
        List<String> values = redis.opsForList().range(source, rangeStart, rangeEnd);
        if (newestFirst && values != null) {
            values = new java.util.ArrayList<>(values);
            java.util.Collections.reverse(values);
        }
        List<Turn> items = values == null ? List.of() : values.stream()
                .map(value -> json.readValue(value, Turn.class)).toList();
        return PagedResult.of(items, page, size, total);
    }

    private String archiveKey(long userId, String conversationId) {
        return ARCHIVE_PREFIX + userId + (conversationId == null ? "" : ":" + conversationId);
    }

    private String metaKey(long userId, String conversationId) {
        return CONVERSATION_PREFIX + userId + ":" + conversationId;
    }

    private String previewKey(long userId, String conversationId) {
        return PREVIEW_PREFIX + userId + ":" + conversationId;
    }

    private String turnIndexKey(long userId, String conversationId, String requestId) {
        return "rag:chat:turn:" + userId + ":" + conversationId + ":" + requestId;
    }

    private String turnIndexSetKey(long userId, String conversationId) {
        return "rag:chat:turn-index:" + userId + ":" + conversationId;
    }

    private ConversationPreview conversationPreview(long userId, String conversationId) {
        String saved = redis.opsForValue().get(previewKey(userId, conversationId));
        if (saved != null) return json.readValue(saved, ConversationPreview.class);
        String archive = archiveKey(userId, conversationId);
        String first = redis.opsForList().index(archive, 0);
        String last = redis.opsForList().index(archive, -1);
        if (first == null) {
            String recent = key(userId, conversationId);
            first = redis.opsForList().index(recent, 0);
            last = redis.opsForList().index(recent, -1);
        }
        if (first == null) return null;
        String firstQuestion = json.readValue(first, Turn.class).question();
        String lastQuestion = json.readValue(last == null ? first : last, Turn.class).question();
        return new ConversationPreview(preview(firstQuestion, 80), preview(lastQuestion, 160));
    }

    private String preview(String question, int maxLength) {
        String normalized = question.replaceAll("\\s+", " ").trim();
        return normalized.length() <= maxLength ? normalized : normalized.substring(0, maxLength);
    }

    private void validatePage(int page, int size) {
        if (page < 0 || size < 1 || size > 100)
            throw new IllegalArgumentException("page must be non-negative and size must be 1 to 100");
    }

    public record Turn(String question, String answer, List<HistoricalSource> sources,
            Boolean provenanceKnown, String turnId, String requestId, String createdAt, Long turnIndex) {
        public Turn(String question, String answer, List<HistoricalSource> sources, Boolean provenanceKnown) {
            this(question, answer, sources, provenanceKnown, null, null, null, null);
        }
        public Turn(String question, String answer) { this(question, answer, List.of(), false); }
        public Turn(String question, String answer, List<HistoricalSource> sources) {
            this(question, answer, sources, false);
        }
        public Turn {
            sources = sources == null ? List.of() : List.copyOf(sources);
            provenanceKnown = Boolean.TRUE.equals(provenanceKnown);
        }
    }
    private record ConversationPreview(String title, String lastQuestion) {}

    public record ConversationView(String conversationId, String updatedAt, String title,
            String lastQuestion) {
        public ConversationView(String conversationId, String updatedAt) {
            this(conversationId, updatedAt, null, null);
        }
    }
}
