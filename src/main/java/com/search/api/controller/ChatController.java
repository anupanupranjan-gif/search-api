// Copyright (c) 2026 Anup Ranjan. Licensed under Apache 2.0 (https://www.apache.org/licenses/LICENSE-2.0)
package com.search.api.controller;

import com.search.api.model.ErrorResponse;
import com.search.api.model.SearchRequest;
import com.search.api.model.SearchResponse;
import com.search.api.model.SearchResponse.SearchHit;
import com.search.api.service.ChatService;
import com.search.api.service.ChatService.ChatMessage;
import com.search.api.service.RagService.RagResult;
import com.search.api.service.SearchService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** NR-218: shopping chat — a catalog search per message, answered by the LLM. */
@RestController
@RequestMapping("/api/v1")
public class ChatController {

    private static final Logger log = LoggerFactory.getLogger(ChatController.class);
    private static final int MAX_MESSAGES = 20;
    private static final int MAX_CHARS = 1000;

    public record ChatRequest(List<ChatMessage> messages, String sessionId, String screenQuery) {}

    private final SearchService searchService;
    private final ChatService chatService;

    public ChatController(SearchService searchService, ChatService chatService) {
        this.searchService = searchService;
        this.chatService = chatService;
    }

    @PostMapping("/chat")
    public ResponseEntity<?> chat(@RequestBody ChatRequest body) {
        List<ChatMessage> messages = body == null || body.messages() == null ? List.of()
                : body.messages().stream()
                    .filter(m -> m != null && m.content() != null && !m.content().isBlank())
                    .map(m -> new ChatMessage("user".equals(m.role()) ? "user" : "assistant",
                            m.content().length() > MAX_CHARS ? m.content().substring(0, MAX_CHARS) : m.content()))
                    .toList();
        if (messages.size() > MAX_MESSAGES) messages = messages.subList(messages.size() - MAX_MESSAGES, messages.size());
        if (messages.isEmpty() || !"user".equals(messages.get(messages.size() - 1).role())) {
            return ResponseEntity.badRequest()
                    .body(ErrorResponse.of("BAD_REQUEST", "The last message must be from the shopper"));
        }

        long start = System.currentTimeMillis();
        try {
            String query = ChatService.retrievalQuery(messages, body.screenQuery());
            SearchRequest req = new SearchRequest();
            req.setQuery(query);
            req.setMode("hybrid");
            req.setPage(0);
            req.setSize(ChatService.MAX_PRODUCTS);
            req.setAutoFilters(true);
            req.setSessionId(body.sessionId());
            SearchResponse found = searchService.search(req);
            List<SearchHit> hits = found.getHits();

            RagResult reply = chatService.reply(messages, hits);
            log.info("Chat: message='{}' searchQuery='{}' products={} ok={} took={}ms",
                    messages.get(messages.size() - 1).content(), query, hits.size(), reply.ok(),
                    System.currentTimeMillis() - start);

            List<Map<String, Object>> products = hits.stream().limit(ChatService.MAX_PRODUCTS).map(h -> {
                Map<String, Object> p = new LinkedHashMap<>();
                p.put("productId", h.getProductId());
                p.put("title", h.getTitle());
                p.put("brand", h.getBrand());
                p.put("price", h.getPrice());
                p.put("rating", h.getRating());
                return p;
            }).toList();

            Map<String, Object> result = new HashMap<>();
            result.put("answer", reply.text());
            result.put("answerOk", reply.ok());
            result.put("searchQuery", query);
            result.put("products", products);
            result.put("appliedFilters", found.getAppliedFilters());
            result.put("autoFiltersRelaxed", found.isAutoFiltersRelaxed());
            result.put("tookMs", System.currentTimeMillis() - start);
            return ResponseEntity.ok(result);
        } catch (Exception e) {
            log.error("Chat failed", e);
            return ResponseEntity.internalServerError()
                    .body(ErrorResponse.of("CHAT_FAILED", "Chat is not available right now"));
        }
    }
}
