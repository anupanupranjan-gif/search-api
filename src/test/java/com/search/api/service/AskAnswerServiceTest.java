// Copyright (c) 2026 Anup Ranjan. Licensed under Apache 2.0 (https://www.apache.org/licenses/LICENSE-2.0)
package com.search.api.service;

import com.search.api.model.SearchResponse.SearchHit;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;

/** NR-245: Ask AI from given product IDs, without a second search. */
class AskAnswerServiceTest {

    private static final Set<String> CATALOGUE = Set.of("A1", "B2", "C3", "D4", "E5", "F6", "G7", "H8", "I9");

    private RagService rag;
    private CacheService cache;
    private List<List<String>> lookups;
    private AskAnswerService service;

    private static SearchHit hit(String id) {
        SearchHit h = new SearchHit();
        h.setProductId(id);
        h.setTitle("Product " + id);
        return h;
    }

    @BeforeEach
    void setUp() {
        rag = mock(RagService.class);
        cache = mock(CacheService.class);
        lookups = new ArrayList<>();
        // Fake catalogue lookup that returns results in REVERSE order, to prove the
        // service restores the caller's order.
        AskAnswerService.ProductLookup lookup = ids -> {
            lookups.add(ids);
            List<SearchHit> out = new ArrayList<>(ids.stream().filter(CATALOGUE::contains).map(AskAnswerServiceTest::hit).toList());
            Collections.reverse(out);
            return out;
        };
        service = new AskAnswerService(lookup, rag, cache);
        when(rag.answer(anyString(), anyList())).thenReturn(new RagService.RagResult("an answer", true));
        when(rag.compare(anyList())).thenReturn(new RagService.RagResult("a comparison", true));
    }

    @Test
    void answersFromTheGivenProductsInTheGivenOrderWithoutSearching() throws Exception {
        var r = service.answer("  which is warmest?  ", List.of("C3", "A1", "B2"), false);

        assertEquals("which is warmest?", r.question());
        assertEquals("an answer", r.answer());
        assertTrue(r.answerOk());
        assertFalse(r.cached());
        assertEquals("answer", r.mode());
        assertEquals(List.of("C3", "A1", "B2"), r.productIds());
        assertEquals(List.of(List.of("C3", "A1", "B2")), lookups, "exactly one lookup, no search");
        verify(rag).answer(eq("which is warmest?"), argThat(hits ->
                hits.stream().map(SearchHit::getProductId).toList().equals(List.of("C3", "A1", "B2"))));
    }

    @Test
    void sharesTheCacheKeyWithGetAsk() throws Exception {
        service.answer("which is warmest?", List.of("A1", "B2"), false);
        String key = CacheService.ragKey("which is warmest?", false, List.of("A1", "B2"));
        verify(cache).getRagAnswer(key);
        verify(cache).putRagAnswer(key, "an answer");
    }

    @Test
    void servesACachedAnswerWithoutCallingTheLlm() throws Exception {
        when(cache.getRagAnswer(anyString())).thenReturn("cached answer");
        var r = service.answer("which is warmest?", List.of("A1", "B2"), false);
        assertTrue(r.cached());
        assertEquals("cached answer", r.answer());
        verifyNoInteractions(rag);
    }

    @Test
    void neverCachesAFailure() throws Exception {
        when(rag.answer(anyString(), anyList())).thenReturn(new RagService.RagResult(RagService.UNAVAILABLE_MESSAGE, false));
        var r = service.answer("which is warmest?", List.of("A1"), false);
        assertFalse(r.answerOk());
        assertEquals(RagService.UNAVAILABLE_MESSAGE, r.answer());
        verify(cache, never()).putRagAnswer(anyString(), anyString());
    }

    @Test
    void skipsUnknownIdsAndRemovesDuplicates() throws Exception {
        var r = service.answer("which is warmest?", List.of("A1", "NOPE", "A1", "B2"), false);
        assertEquals(List.of("A1", "B2"), r.productIds());
        assertEquals(List.of(List.of("A1", "NOPE", "B2")), lookups);
        verify(cache).getRagAnswer(CacheService.ragKey("which is warmest?", false, List.of("A1", "B2")));
    }

    @Test
    void compareUsesTheCompareModeAndKey() throws Exception {
        var r = service.answer("compare these", List.of("A1", "B2", "C3"), true);
        assertEquals("comparison", r.mode());
        assertEquals("a comparison", r.answer());
        verify(rag).compare(anyList());
        verify(rag, never()).answer(anyString(), anyList());
        verify(cache).getRagAnswer(CacheService.ragKey("compare these", true, List.of("A1", "B2", "C3")));
    }

    @Test
    void rejectsBadInputBeforeAnyLookup() {
        Map<String, Runnable> bad = Map.of(
                "blank question", () -> call("  ", List.of("A1"), false),
                "question too long", () -> call("x".repeat(501), List.of("A1"), false),
                "no ids", () -> call("which?", List.of(), false),
                "null ids", () -> call("which?", null, false),
                "too many ids", () -> call("which?", List.of("A1", "B2", "C3", "D4", "E5", "F6", "G7", "H8", "I9"), false),
                "too many to compare", () -> call("which?", List.of("A1", "B2", "C3", "D4", "E5", "F6"), true),
                "one id to compare", () -> call("which?", List.of("A1", "A1"), true),
                "invalid id format", () -> call("which?", List.of("A1", "../etc/passwd"), false));
        bad.forEach((label, call) ->
                assertThrows(AskAnswerService.InvalidAskRequestException.class, call::run, label));
        assertTrue(lookups.isEmpty(), "validation must happen before the Elasticsearch call");
        verifyNoInteractions(rag, cache);
    }

    @Test
    void failsClearlyWhenNothingUsableExists() {
        var none = assertThrows(AskAnswerService.InvalidAskRequestException.class,
                () -> service.answer("which?", List.of("NOPE1", "NOPE2"), false));
        assertEquals("none of the given products exist", none.getMessage());

        var oneLeft = assertThrows(AskAnswerService.InvalidAskRequestException.class,
                () -> service.answer("compare", List.of("A1", "NOPE"), true));
        assertTrue(oneLeft.getMessage().contains("at least 2"));
        verifyNoInteractions(rag);
    }

    @Test
    void parsesBatchIds() {
        assertEquals(List.of("A1", "B2"), AskAnswerService.parseBatchIds(" A1, ,B2,A1 "));
        String fifty = String.join(",", java.util.stream.IntStream.range(0, 50).mapToObj(i -> "P" + i).toList());
        assertEquals(50, AskAnswerService.parseBatchIds(fifty).size());
        for (String bad : new String[]{null, "", " , ", fifty + ",P50", "A1,../x", "A1,a b"}) {
            assertThrows(AskAnswerService.InvalidAskRequestException.class, () -> AskAnswerService.parseBatchIds(bad), String.valueOf(bad));
        }
    }

    private void call(String q, List<String> ids, boolean compare) {
        try {
            service.answer(q, ids, compare);
        } catch (AskAnswerService.InvalidAskRequestException e) {
            throw e;
        } catch (Exception e) {
            throw new AssertionError(e);
        }
    }
}
