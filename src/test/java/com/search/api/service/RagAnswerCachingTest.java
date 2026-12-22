// Copyright (c) 2026 Anup Ranjan. Licensed under Apache 2.0 (https://www.apache.org/licenses/LICENSE-2.0)
package com.search.api.service;

import com.search.api.model.SearchResponse.SearchHit;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/** NR-213 / NR-214 / NR-215. */
class RagAnswerCachingTest {

    @Test
    void ragKeyChangesWithProductsQuestionAndMode() {
        String k = CacheService.ragKey("warm boots?", false, List.of("a", "b"));
        assertEquals(k, CacheService.ragKey("warm boots?", false, List.of("a", "b")));
        assertEquals(k, CacheService.ragKey("  warm boots?  ", false, List.of("a", "b")));
        // different filters/tenant/mode => different products => different key
        assertNotEquals(k, CacheService.ragKey("warm boots?", false, List.of("a", "c")));
        assertNotEquals(k, CacheService.ragKey("warm boots?", false, List.of("b", "a")));
        assertNotEquals(k, CacheService.ragKey("warm boots?", true, List.of("a", "b")));
        assertNotEquals(k, CacheService.ragKey("cheap boots?", false, List.of("a", "b")));
        assertEquals(64, k.length());
    }

    @Test
    void llmDownGivesFriendlyFailureNotRawException() {
        RagService rag = new RagService();
        // nothing listens on port 1 — connection refused
        ReflectionTestUtils.setField(rag, "ollamaBaseUrl", "http://127.0.0.1:1");
        ReflectionTestUtils.setField(rag, "ollamaModel", "x");
        ReflectionTestUtils.setField(rag, "timeoutSeconds", 2);

        SearchHit hit = new SearchHit();
        hit.setTitle("Boot");
        hit.setPrice(50.0);
        hit.setRating(4.0);

        RagService.RagResult answer = rag.answer("warm boots?", List.of(hit));
        assertFalse(answer.ok(), "a failure must not be cacheable");
        assertEquals(RagService.UNAVAILABLE_MESSAGE, answer.text());
        assertFalse(answer.text().toLowerCase().contains("null"));

        RagService.RagResult cmp = rag.compare(List.of(hit, hit));
        assertFalse(cmp.ok());
        assertEquals(RagService.UNAVAILABLE_MESSAGE, cmp.text());
    }
}
