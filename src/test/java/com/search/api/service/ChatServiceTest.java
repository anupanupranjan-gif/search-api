// Copyright (c) 2026 Anup Ranjan. Licensed under Apache 2.0 (https://www.apache.org/licenses/LICENSE-2.0)
package com.search.api.service;

import com.search.api.model.SearchResponse.SearchHit;
import com.search.api.service.ChatService.ChatMessage;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/** NR-218. */
class ChatServiceTest {

    private static ChatMessage u(String t) { return new ChatMessage("user", t); }
    private static ChatMessage a(String t) { return new ChatMessage("assistant", t); }

    @Test
    void standaloneMessageIsSearchedAsIs() {
        assertEquals("waterproof hiking boots under $100",
                ChatService.retrievalQuery(List.of(u("waterproof hiking boots under $100")), "laptops"));
    }

    @Test
    void followUpIsSearchedWithTheConversationTopic() {
        List<ChatMessage> msgs = List.of(
                u("waterproof hiking boots under $100"), a("Here are some boots..."),
                u("which of these has the best rating?"));
        assertEquals("waterproof hiking boots under $100 which of these has the best rating?",
                ChatService.retrievalQuery(msgs, null));
    }

    @Test
    void chainedFollowUpsKeepTheOriginalTopic() {
        List<ChatMessage> msgs = List.of(
                u("warm winter jacket for women"), a("..."),
                u("any cheaper ones?"), a("..."),
                u("in black"));
        assertEquals("warm winter jacket for women in black", ChatService.retrievalQuery(msgs, null));
    }

    @Test
    void firstFollowUpFallsBackToTheSearchOnScreen() {
        assertEquals("bluetooth speaker which is cheapest?",
                ChatService.retrievalQuery(List.of(u("which is cheapest?")), "bluetooth speaker"));
        assertEquals("which is cheapest?", ChatService.retrievalQuery(List.of(u("which is cheapest?")), ""));
    }

    @Test
    void newTopicStartsAFreshSearch() {
        List<ChatMessage> msgs = List.of(
                u("waterproof hiking boots under $100"), a("..."),
                u("now show me a good camping stove for backpacking"));
        assertEquals("now show me a good camping stove for backpacking", ChatService.retrievalQuery(msgs, null));
    }

    @Test
    void promptHasRetrievedProductsHistoryAndLatestMessage() {
        ChatService svc = new ChatService();
        ReflectionTestUtils.setField(svc, "chatPromptOverride", "");
        SearchHit h = new SearchHit();
        h.setTitle("Trail Boot X");
        h.setBrand("Acme");
        h.setPrice(89.5);
        h.setRating(4.6);
        List<ChatMessage> msgs = List.of(u("hiking boots"), a("Try Trail Boot X."), u("is it waterproof?"));
        String prompt = svc.buildPrompt(msgs, 2, "is it waterproof?", List.of(h));
        assertTrue(prompt.contains("\"Trail Boot X\" | Brand: Acme | Price: $89.50"));
        assertTrue(prompt.contains("Shopper: hiking boots\nAssistant: Try Trail Boot X.\n"));
        assertTrue(prompt.endsWith("Shopper: is it waterproof?\nAssistant:"));
    }

    @Test
    void llmDownGivesFriendlyFailure() {
        ChatService svc = new ChatService();
        ReflectionTestUtils.setField(svc, "ollamaBaseUrl", "http://127.0.0.1:1");
        ReflectionTestUtils.setField(svc, "ollamaModel", "x");
        ReflectionTestUtils.setField(svc, "timeoutSeconds", 2);
        ReflectionTestUtils.setField(svc, "chatPromptOverride", "");
        RagService.RagResult r = svc.reply(List.of(u("boots")), List.of());
        assertFalse(r.ok());
        assertEquals(RagService.UNAVAILABLE_MESSAGE, r.text());
    }
}
