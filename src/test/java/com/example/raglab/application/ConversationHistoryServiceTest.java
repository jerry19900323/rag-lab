package com.example.raglab.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.time.Duration;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.core.ListOperations;
import org.springframework.data.redis.core.SetOperations;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;

class ConversationHistoryServiceTest {
    private final StringRedisTemplate redis = mock(StringRedisTemplate.class);
    @SuppressWarnings("unchecked")
    private final ListOperations<String, String> lists = mock(ListOperations.class);
    @SuppressWarnings("unchecked")
    private final SetOperations<String, String> sets = mock(SetOperations.class);
    @SuppressWarnings("unchecked")
    private final ValueOperations<String, String> values = mock(ValueOperations.class);

    @Test
    void boundsHistoryToConfiguredTurnsPerUser() {
        when(redis.opsForList()).thenReturn(lists);
        when(lists.range("rag:chat:history:7", -10, -1))
                .thenReturn(List.of("{\"question\":\"李二龙是谁\",\"answer\":\"工程师\"}"));
        ConversationHistoryService history = new ConversationHistoryService(redis, 10, Duration.ofHours(24));

        assertThat(history.recent(7L)).containsExactly(new ConversationHistoryService.Turn("李二龙是谁", "工程师"));
        history.append(7L, "他做过什么", "开发过支付系统");

        verify(lists).trim("rag:chat:history:7", -10, -1);
        verify(redis).expire("rag:chat:history:7", Duration.ofHours(24));
    }

    @Test
    void storesOriginalGenerationAndContentForHistoricalCitation() {
        when(redis.opsForList()).thenReturn(lists);
        ConversationHistoryService history = new ConversationHistoryService(redis, 10, Duration.ofHours(24));
        ChunkSearchHit original = new ChunkSearchHit("doc", "old-ingestion", "manual.pdf", "PDF", 4,
                "old source text", 10, 25, List.of(), 1.0);
        history.append(7L, null, "question", "answer [1]", List.of(original));
        org.mockito.ArgumentCaptor<String> saved = org.mockito.ArgumentCaptor.forClass(String.class);
        verify(lists).rightPush(org.mockito.ArgumentMatchers.eq("rag:chat:history:7"), saved.capture());
        when(lists.range("rag:chat:history:7", -10, -1)).thenReturn(List.of(saved.getValue()));
        ConversationHistoryService.Turn turn = history.recent(7L).get(0);
        assertThat(turn.sources()).hasSize(1);
        assertThat(turn.sources().get(0).number()).isEqualTo(1);
        assertThat(turn.sources().get(0).source().ingestionId()).isEqualTo("old-ingestion");
        assertThat(turn.sources().get(0).source().content()).isEqualTo("old source text");
    }

    @Test
    void createsListsAndDeletesOnlyCurrentUsersConversation() {
        when(redis.opsForSet()).thenReturn(sets);
        when(redis.opsForValue()).thenReturn(values);
        when(redis.opsForList()).thenReturn(lists);
        ConversationHistoryService history = new ConversationHistoryService(redis, 10, Duration.ofHours(24));

        var created = history.create(7L);
        String id = created.conversationId();
        String metadataKey = "rag:chat:conversation:7:" + id;
        verify(values).set(metadataKey, created.updatedAt(), Duration.ofHours(24));
        verify(sets).add("rag:chat:conversation-index:7", id);

        when(sets.members("rag:chat:conversation-index:7")).thenReturn(Set.of(id));
        when(values.get(metadataKey)).thenReturn(created.updatedAt());
        assertThat(history.list(7L)).containsExactly(created);

        assertThatThrownBy(() -> history.recent(8L, id))
                .isInstanceOf(IllegalArgumentException.class);
        when(redis.hasKey(metadataKey)).thenReturn(true);
        history.delete(7L, id);
        verify(redis).delete("rag:chat:history:7:" + id);
        verify(redis).delete(metadataKey);
        verify(sets).remove("rag:chat:conversation-index:7", id);
    }

    @Test
    void readsAndWritesOnlyTheSelectedConversationHistory() {
        when(redis.opsForList()).thenReturn(lists);
        when(redis.opsForValue()).thenReturn(values);
        String id = "df6a1786-54c1-4dd5-849e-5c362997a26e";
        String key = "rag:chat:history:7:" + id;
        when(redis.hasKey("rag:chat:conversation:7:" + id)).thenReturn(true);
        when(lists.range(key, -10, -1)).thenReturn(List.of("{\"question\":\"Q\",\"answer\":\"A\"}"));
        ConversationHistoryService history = new ConversationHistoryService(redis, 10, Duration.ofHours(24));

        assertThat(history.recent(7L, id)).containsExactly(new ConversationHistoryService.Turn("Q", "A"));
        history.append(7L, id, "next", "reply");

        verify(lists).trim(key, -10, -1);
        verify(redis).expire(key, Duration.ofHours(24));
        verify(values).set(org.mockito.ArgumentMatchers.eq("rag:chat:conversation:7:" + id),
                org.mockito.ArgumentMatchers.anyString(), org.mockito.ArgumentMatchers.eq(Duration.ofHours(24)));
    }

    @Test
    void repeatedDocumentAndChatTurnsReadAndWriteTheSameConversationKeys() {
        when(redis.opsForList()).thenReturn(lists);
        when(redis.opsForValue()).thenReturn(values);
        String documentConversation = "df6a1786-54c1-4dd5-849e-5c362997a26e";
        String documentKey = "rag:chat:history:7:" + documentConversation;
        when(redis.hasKey("rag:chat:conversation:7:" + documentConversation)).thenReturn(true);
        when(lists.range(documentKey, -10, -1)).thenReturn(
                List.of(), List.of("{\"question\":\"D1\",\"answer\":\"A1\"}"),
                List.of("{\"question\":\"D1\",\"answer\":\"A1\"}",
                        "{\"question\":\"D2\",\"answer\":\"A2\"}"),
                List.of("{\"question\":\"D1\",\"answer\":\"A1\"}",
                        "{\"question\":\"D2\",\"answer\":\"A2\"}",
                        "{\"question\":\"D3\",\"answer\":\"A3\"}"),
                List.of("{\"question\":\"D1\",\"answer\":\"A1\"}",
                        "{\"question\":\"D2\",\"answer\":\"A2\"}",
                        "{\"question\":\"D3\",\"answer\":\"A3\"}",
                        "{\"question\":\"D4\",\"answer\":\"A4\"}"));
        String chatKey = "rag:chat:history:7";
        when(lists.range(chatKey, -10, -1)).thenReturn(
                List.of(), List.of("{\"question\":\"C1\",\"answer\":\"A1\"}"),
                List.of("{\"question\":\"C1\",\"answer\":\"A1\"}",
                        "{\"question\":\"C2\",\"answer\":\"A2\"}"));
        ConversationHistoryService history = new ConversationHistoryService(redis, 10, Duration.ofHours(24));

        for (int turn = 1; turn <= 5; turn++) {
            assertThat(history.recent(7L, documentConversation)).hasSize(turn - 1);
            history.append(7L, documentConversation, "D" + turn, "A" + turn);
        }
        for (int turn = 1; turn <= 3; turn++) {
            assertThat(history.recent(7L, null)).hasSize(turn - 1);
            history.append(7L, null, "C" + turn, "A" + turn);
        }

        org.mockito.Mockito.verify(lists, org.mockito.Mockito.times(5))
                .range(documentKey, -10, -1);
        org.mockito.Mockito.verify(lists, org.mockito.Mockito.times(5))
                .rightPush(org.mockito.ArgumentMatchers.eq(documentKey), org.mockito.ArgumentMatchers.anyString());
        org.mockito.Mockito.verify(lists, org.mockito.Mockito.times(3))
                .range(chatKey, -10, -1);
        org.mockito.Mockito.verify(lists, org.mockito.Mockito.times(3))
                .rightPush(org.mockito.ArgumentMatchers.eq(chatKey), org.mockito.ArgumentMatchers.anyString());
    }

    @Test
    void pagesCompleteHistoryAndCountsBeyondRecentWindow() {
        when(redis.opsForList()).thenReturn(lists);
        String id = "df6a1786-54c1-4dd5-849e-5c362997a26e";
        String archive = "rag:chat:archive:7:" + id;
        when(redis.hasKey("rag:chat:conversation:7:" + id)).thenReturn(true);
        when(lists.size(archive)).thenReturn(12L);
        when(lists.range(archive, 0, 1)).thenReturn(List.of(
                "{\"question\":\"first\",\"answer\":\"one\"}",
                "{\"question\":\"second\",\"answer\":\"two\"}"));
        ConversationHistoryService history = new ConversationHistoryService(redis, 10, Duration.ofHours(24));

        PagedResult<ConversationHistoryService.Turn> page = history.page(7L, id, 0, 2);

        assertThat(page.totalElements()).isEqualTo(12);
        assertThat(page.items()).extracting(ConversationHistoryService.Turn::question)
                .containsExactly("first", "second");
    }

    @Test
    void conversationPreviewUsesFirstQuestionAndUpdatesLastQuestion() {
        when(redis.opsForList()).thenReturn(lists);
        when(redis.opsForValue()).thenReturn(values);
        String id = "df6a1786-54c1-4dd5-849e-5c362997a26e";
        String previewKey = "rag:chat:conversation-preview:7:" + id;
        when(redis.hasKey("rag:chat:conversation:7:" + id)).thenReturn(true);
        ConversationHistoryService history = new ConversationHistoryService(redis, 10, Duration.ofHours(24));

        history.append(7L, id, "  First   question?  ", "first answer");
        org.mockito.ArgumentCaptor<String> previews = org.mockito.ArgumentCaptor.forClass(String.class);
        verify(values).set(org.mockito.ArgumentMatchers.eq(previewKey), previews.capture(),
                org.mockito.ArgumentMatchers.eq(Duration.ofHours(24)));
        when(values.get(previewKey)).thenReturn(previews.getValue());
        history.append(7L, id, "Second question?", "second answer");

        org.mockito.Mockito.verify(values, org.mockito.Mockito.times(2)).set(
                org.mockito.ArgumentMatchers.eq(previewKey), previews.capture(),
                org.mockito.ArgumentMatchers.eq(Duration.ofHours(24)));
        String updated = previews.getAllValues().get(previews.getAllValues().size() - 1);
        assertThat(updated).contains("First question?", "Second question?");
    }

    @Test
    void pagesConversationsAndMessagesNewestFirst() {
        when(redis.opsForSet()).thenReturn(sets);
        when(redis.opsForValue()).thenReturn(values);
        when(redis.opsForList()).thenReturn(lists);
        String id = "df6a1786-54c1-4dd5-849e-5c362997a26e";
        when(sets.members("rag:chat:conversation-index:7")).thenReturn(Set.of(id));
        when(values.get("rag:chat:conversation:7:" + id)).thenReturn("2026-12-12T10:00:00Z");
        when(values.get("rag:chat:conversation-preview:7:" + id)).thenReturn(
                "{\"title\":\"First question\",\"lastQuestion\":\"Recent question\"}");
        when(redis.hasKey("rag:chat:conversation:7:" + id)).thenReturn(true);
        String archive = "rag:chat:archive:7:" + id;
        when(lists.size(archive)).thenReturn(5L);
        when(lists.range(archive, 3, 4)).thenReturn(List.of(
                "{\"question\":\"fourth\",\"answer\":\"A4\"}",
                "{\"question\":\"fifth\",\"answer\":\"A5\"}"));
        ConversationHistoryService history = new ConversationHistoryService(redis, 10, Duration.ofHours(24));

        PagedResult<ConversationHistoryService.ConversationView> conversations =
                history.pageConversations(7L, 0, 20);
        PagedResult<ConversationHistoryService.Turn> messages = history.page(7L, id, 0, 2, true);

        assertThat(conversations.totalElements()).isEqualTo(1);
        assertThat(conversations.items().get(0).title()).isEqualTo("First question");
        assertThat(conversations.items().get(0).lastQuestion()).isEqualTo("Recent question");
        assertThat(messages.items()).extracting(ConversationHistoryService.Turn::question)
                .containsExactly("fifth", "fourth");
        assertThat(messages.totalElements()).isEqualTo(5);
    }

    @Test
    void stableRequestIdsResolveExactTurnsAndContinuousRange() {
        when(redis.opsForList()).thenReturn(lists);
        when(redis.opsForValue()).thenReturn(values);
        when(redis.opsForSet()).thenReturn(sets);
        String conversation="stable-conversation";
        String archive="rag:chat:archive:7:"+conversation;
        when(lists.size(archive)).thenReturn(0L,0L,1L,1L);
        when(lists.range("rag:chat:history:7:"+conversation,0,-1)).thenReturn(null,null);
        when(redis.hasKey("rag:chat:conversation:7:"+conversation)).thenReturn(true);
        ConversationHistoryService history=new ConversationHistoryService(redis,10,Duration.ofHours(24));
        history.append(7L,conversation,"request-one","first question","first answer",List.of());
        history.append(7L,conversation,"request-two","second question","second answer",List.of());
        verify(values).set(org.mockito.ArgumentMatchers.eq("rag:chat:turn:7:"+conversation+":request-one"),org.mockito.ArgumentMatchers.eq("0"),org.mockito.ArgumentMatchers.eq(Duration.ofHours(24)));
        verify(values).set(org.mockito.ArgumentMatchers.eq("rag:chat:turn:7:"+conversation+":request-two"),org.mockito.ArgumentMatchers.eq("1"),org.mockito.ArgumentMatchers.eq(Duration.ofHours(24)));
        verify(lists,org.mockito.Mockito.times(2)).rightPush(org.mockito.ArgumentMatchers.eq(archive),org.mockito.ArgumentMatchers.anyString());
        org.mockito.Mockito.when(lists.index(archive,0L)).thenReturn("{\"question\":\"first question\",\"answer\":\"first answer\",\"requestId\":\"request-one\",\"turnIndex\":1}");
        org.mockito.Mockito.when(lists.index(archive,1L)).thenReturn("{\"question\":\"second question\",\"answer\":\"second answer\",\"requestId\":\"request-two\",\"turnIndex\":2}");
        when(values.get("rag:chat:turn:7:"+conversation+":request-one")).thenReturn("0");
        when(values.get("rag:chat:turn:7:"+conversation+":request-two")).thenReturn("1");
        assertThat(history.findByRequestId(7L,conversation,"request-two").question()).isEqualTo("second question");
        assertThat(history.findContinuousTurns(7L,conversation,List.of("request-one","request-two")))
                .extracting(ConversationHistoryService.Turn::question).containsExactly("first question","second question");
        assertThat(history.findContinuousTurns(7L,conversation,List.of("request-two","request-one"))).isEmpty();
    }

    @Test
    void listsLegacyConversationWithPreviewFromStoredTurns() {
        when(redis.opsForSet()).thenReturn(sets);
        when(redis.opsForValue()).thenReturn(values);
        when(redis.opsForList()).thenReturn(lists);
        String id = "df6a1786-54c1-4dd5-849e-5c362997a26e";
        when(sets.members("rag:chat:conversation-index:7")).thenReturn(Set.of(id));
        when(values.get("rag:chat:conversation:7:" + id)).thenReturn("2026-12-12T10:00:00Z");
        when(lists.index("rag:chat:archive:7:" + id, 0)).thenReturn(
                "{\"question\":\"First old question\",\"answer\":\"A1\"}");
        when(lists.index("rag:chat:archive:7:" + id, -1)).thenReturn(
                "{\"question\":\"Latest old question\",\"answer\":\"A2\"}");
        ConversationHistoryService history = new ConversationHistoryService(redis, 10, Duration.ofHours(24));

        var item = history.pageConversations(7L, 0, 20).items().get(0);

        assertThat(item.title()).isEqualTo("First old question");
        assertThat(item.lastQuestion()).isEqualTo("Latest old question");
        when(redis.hasKey("rag:chat:conversation:7:" + id)).thenReturn(true);
        history.append(7L, id, "New question", "new answer");
        org.mockito.ArgumentCaptor<String> saved = org.mockito.ArgumentCaptor.forClass(String.class);
        verify(values).set(org.mockito.ArgumentMatchers.eq("rag:chat:conversation-preview:7:" + id),
                saved.capture(), org.mockito.ArgumentMatchers.eq(Duration.ofHours(24)));
        assertThat(saved.getValue()).contains("First old question", "New question");
    }

    @Test
    void conversationPagesAreOrderedByRecentActivity() {
        when(redis.opsForSet()).thenReturn(sets);
        when(redis.opsForValue()).thenReturn(values);
        when(redis.opsForList()).thenReturn(lists);
        when(sets.members("rag:chat:conversation-index:7")).thenReturn(Set.of("one", "two", "three"));
        when(values.get("rag:chat:conversation:7:one")).thenReturn("2026-12-12T08:00:00Z");
        when(values.get("rag:chat:conversation:7:two")).thenReturn("2026-12-12T10:00:00Z");
        when(values.get("rag:chat:conversation:7:three")).thenReturn("2026-12-12T09:00:00Z");
        ConversationHistoryService history = new ConversationHistoryService(redis, 10, Duration.ofHours(24));

        var first = history.pageConversations(7L, 0, 2);
        var second = history.pageConversations(7L, 1, 2);

        assertThat(first.items()).extracting(ConversationHistoryService.ConversationView::conversationId)
                .containsExactly("two", "three");
        assertThat(second.items()).extracting(ConversationHistoryService.ConversationView::conversationId)
                .containsExactly("one");
        assertThat(first.totalElements()).isEqualTo(3);
        assertThat(first.totalPages()).isEqualTo(2);
    }
}
