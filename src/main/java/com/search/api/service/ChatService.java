// Copyright (c) 2026 Anup Ranjan. Licensed under Apache 2.0 (https://www.apache.org/licenses/LICENSE-2.0)
package com.search.api.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.search.api.model.SearchResponse.SearchHit;
import com.search.api.service.RagService.RagResult;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * NR-218: server-side shopping chat. Every shopper message runs a fresh catalog
 * search (retrieval), and the LLM answers from those products plus the recent
 * conversation (generation) — real RAG, replacing the old sidebar that called
 * Ollama from the browser with whatever products happened to be on screen.
 *
 * Uses HttpURLConnection, not java.net.http.HttpClient (banned — Java 25 AArch64
 * SSL bug; see NR-216 for the older call sites still using it).
 */
@Service
public class ChatService {

    private static final Logger log = LoggerFactory.getLogger(ChatService.class);

    public record ChatMessage(String role, String content) {}

    public static final int MAX_PRODUCTS = 8;
    private static final int HISTORY_MESSAGES = 6;
    private static final int HISTORY_CHARS = 300;

    // Words that point back at earlier products/topic ("which of these is cheapest?").
    private static final Set<String> REFERENCE_WORDS = Set.of(
            "these", "those", "them", "they", "it", "its", "ones", "one", "above",
            "first", "second", "third", "top", "both", "either", "other", "others",
            "cheaper", "cheapest", "pricier", "better", "best");

    private static final String DEFAULT_CHAT_PROMPT_TEMPLATE = """
            You are a shopping assistant for an online store.
            Answer the shopper's latest message using ONLY the products below, which were
            just found in the catalog for that message. Be concise (2-3 sentences) and
            mention products by name. If none of the products fit, say so and suggest
            what to search for instead. Never make up product details.

            Products:
            %s
            Conversation so far:
            %s
            Shopper: %s
            Assistant:""";

    @Value("${ollama.base-url:http://host.docker.internal:11434}")
    private String ollamaBaseUrl;

    @Value("${ollama.model:gemma3:1b}")
    private String ollamaModel;

    @Value("${ollama.timeout-seconds:10}")
    private int timeoutSeconds;

    @Value("${prompts.rag-chat:}")
    private String chatPromptOverride;

    private final ObjectMapper objectMapper = new ObjectMapper();

    /**
     * What to search the catalog for. A standalone message is searched as-is. A
     * follow-up ("which of these is cheapest?", "any in red?") is searched together
     * with the conversation's topic: the most recent earlier shopper message that
     * was itself standalone, or else the search the shopper had on screen.
     */
    public static String retrievalQuery(List<ChatMessage> messages, String screenQuery) {
        List<String> userTexts = new ArrayList<>();
        for (ChatMessage m : messages) {
            if ("user".equals(m.role()) && m.content() != null && !m.content().isBlank()) {
                userTexts.add(m.content().trim());
            }
        }
        if (userTexts.isEmpty()) return "";
        String latest = userTexts.get(userTexts.size() - 1);
        if (!isFollowUp(latest)) return latest;

        String topic = null;
        for (int i = userTexts.size() - 2; i >= 0; i--) {
            if (!isFollowUp(userTexts.get(i))) { topic = userTexts.get(i); break; }
        }
        if (topic == null && screenQuery != null && !screenQuery.isBlank()) topic = screenQuery.trim();
        return topic == null ? latest : topic + " " + latest;
    }

    static boolean isFollowUp(String text) {
        String[] words = text.toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9$ ]", " ").trim().split("\\s+");
        if (words.length <= 3) return true;
        for (String w : words) if (REFERENCE_WORDS.contains(w)) return true;
        return false;
    }

    public RagResult reply(List<ChatMessage> messages, List<SearchHit> products) {
        String latest = "";
        int latestIdx = -1;
        for (int i = messages.size() - 1; i >= 0; i--) {
            if ("user".equals(messages.get(i).role())) { latest = messages.get(i).content().trim(); latestIdx = i; break; }
        }
        try {
            String prompt = buildPrompt(messages, latestIdx, latest, products);
            String body = objectMapper.writeValueAsString(Map.of(
                    "model", ollamaModel,
                    "prompt", prompt,
                    "stream", false,
                    "keep_alive", "30m",
                    "options", Map.of("temperature", 0.3, "num_predict", 250)));

            HttpURLConnection conn = (HttpURLConnection) URI.create(ollamaBaseUrl + "/api/generate").toURL().openConnection();
            conn.setRequestMethod("POST");
            conn.setRequestProperty("Content-Type", "application/json");
            conn.setConnectTimeout(3000);
            conn.setReadTimeout(timeoutSeconds * 1000);
            conn.setDoOutput(true);
            try (OutputStream os = conn.getOutputStream()) {
                os.write(body.getBytes(StandardCharsets.UTF_8));
            }
            int status = conn.getResponseCode();
            if (status != 200) {
                log.warn("Chat: Ollama returned status {}", status);
                return RagResult.failure(RagService.UNAVAILABLE_MESSAGE);
            }
            JsonNode json;
            try (InputStream in = conn.getInputStream()) {
                json = objectMapper.readTree(in);
            }
            String text = json.path("response").asText("").trim();
            if (text.isBlank()) {
                log.warn("Chat: empty LLM reply for '{}'", latest);
                return RagResult.failure(RagService.NO_ANSWER_MESSAGE);
            }
            return RagResult.success(text);
        } catch (Exception e) {
            log.error("Chat failed for '{}'", latest, e);
            return RagResult.failure(RagService.UNAVAILABLE_MESSAGE);
        }
    }

    String buildPrompt(List<ChatMessage> messages, int latestIdx, String latest, List<SearchHit> products) {
        StringBuilder ctx = new StringBuilder();
        for (int i = 0; i < Math.min(products.size(), MAX_PRODUCTS); i++) {
            SearchHit p = products.get(i);
            ctx.append(String.format("%d. \"%s\" | Brand: %s | Price: $%.2f | Rating: %.1f/5 | Category: %s%n",
                    i + 1,
                    p.getTitle() != null ? p.getTitle() : "N/A",
                    p.getBrand() != null ? p.getBrand() : "N/A",
                    p.getPrice() != null ? p.getPrice() : 0.0,
                    p.getRating() != null ? p.getRating() : 0.0,
                    p.getCategory() != null ? p.getCategory() : "N/A"));
        }
        if (ctx.isEmpty()) ctx.append("(no matching products found)\n");

        StringBuilder history = new StringBuilder();
        int end = latestIdx < 0 ? messages.size() : latestIdx;
        for (int i = Math.max(0, end - HISTORY_MESSAGES); i < end; i++) {
            ChatMessage m = messages.get(i);
            String c = m.content() == null ? "" : m.content().trim();
            if (c.length() > HISTORY_CHARS) c = c.substring(0, HISTORY_CHARS) + "…";
            history.append("user".equals(m.role()) ? "Shopper: " : "Assistant: ").append(c).append('\n');
        }
        if (history.isEmpty()) history.append("(this is the first message)\n");

        String template = (chatPromptOverride != null && !chatPromptOverride.isBlank())
                ? chatPromptOverride : DEFAULT_CHAT_PROMPT_TEMPLATE;
        return String.format(template, ctx, history, latest);
    }
}
