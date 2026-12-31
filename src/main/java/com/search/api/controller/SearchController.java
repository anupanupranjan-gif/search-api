// Copyright (c) 2026 Anup Ranjan. Licensed under Apache 2.0 (https://www.apache.org/licenses/LICENSE-2.0)
package com.search.api.controller;

import com.search.api.model.ClickEvent;
import com.search.api.model.ErrorResponse;
import com.search.api.model.SearchRequest;
import com.search.api.model.SearchResponse;
import com.search.api.service.AskAnswerService;
import com.search.api.service.CacheService;
import com.search.api.service.ClickEventProducer;
import com.search.api.service.QueryRewriteService;
import com.search.api.service.RagService;
import com.search.api.config.MetricsConfig;
import com.search.api.service.SearchService;

import io.micrometer.core.instrument.Timer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

@RestController
@RequestMapping("/api/v1")
public class SearchController {

    private static final Logger log = LoggerFactory.getLogger(SearchController.class);
    private final SearchService searchService;
    private final QueryRewriteService queryRewriteService;
    private final RagService ragService;
    private final CacheService cacheService;
    private final ClickEventProducer clickEventProducer;
    private final AskAnswerService askAnswerService;

    @Value("${nexarank.api.base-url:http://nexarank-api.default.svc.cluster.local/api/v1}")
    private String nexarankBaseUrl;
    private final Timer searchLatencyTimer;

    // Shared secret nexarank-api requires (NR-179) before it trusts the
    // X-Tenant-Id/X-Project-Id headers on these direct calls. Without it every
    // search-event / zero-result / recovery call was rejected with 403.
    @Value("${nexarank.api-key:}")
    private String nexarankApiKey;

    // NR-59 recovery waits on an LLM call in nexarank-api; 3s was shorter than
    // gemma3:1b takes, so recovery could never return a suggestion.
    @Value("${nexarank.recovery-timeout-ms:8000}")
    private long recoveryTimeoutMs;

    @Value("${ask.local-rewrite:false}")
    private boolean askLocalRewrite;

    public SearchController(SearchService searchService,
                            QueryRewriteService queryRewriteService,
                            RagService ragService,
                            CacheService cacheService,
                            ClickEventProducer clickEventProducer,
                            MetricsConfig metricsConfig,
                            AskAnswerService askAnswerService) {
        this.searchService = searchService;
        this.queryRewriteService = queryRewriteService;
        this.ragService = ragService;
        this.cacheService = cacheService;
        this.clickEventProducer = clickEventProducer;
        this.searchLatencyTimer = metricsConfig.getSearchLatencyTimer();
        this.askAnswerService = askAnswerService;
    }

    @GetMapping("/search")
    public ResponseEntity<?> search(
            @RequestParam String q,
            @RequestParam(defaultValue = "hybrid") String mode,
            @RequestParam(required = false) String category,
            @RequestParam(required = false) String brand,
            @RequestParam(required = false) Double minPrice,
            @RequestParam(required = false) Double maxPrice,
            @RequestParam(defaultValue = "0") int page,
            @RequestParam(defaultValue = "20") int size,
            @RequestParam(defaultValue = "false") boolean rewrite,
            @RequestParam(required = false) String sessionId,
            @RequestParam(required = false) Double minRating,
            @RequestParam(defaultValue = "true") boolean autoFilters,
            @RequestParam(required = false) String sort,
            @RequestParam java.util.Map<String, String> allParams
    ) {
        if (q == null || q.isBlank()) {
            return ResponseEntity.badRequest()
                    .body(ErrorResponse.of("BAD_REQUEST", "Query parameter 'q' is required"));
        }
        if (!mode.equals("hybrid") && !mode.equals("vector") && !mode.equals("keyword")) {
            return ResponseEntity.badRequest()
                    .body(ErrorResponse.of("BAD_REQUEST", "mode must be one of: hybrid, vector, keyword"));
        }
        final com.search.api.model.SortOrder sortOrder;
        try {
            sortOrder = com.search.api.model.SortOrder.parse(sort);
        } catch (IllegalArgumentException e) {
            return ResponseEntity.badRequest().body(ErrorResponse.of("BAD_REQUEST", e.getMessage()));
        }
        final int effectiveSize = Math.min(size, 100);
        final String finalQuery = rewrite && !q.trim().equals("*")
                ? queryRewriteService.rewrite(q) : q;
        final String rewrittenQuery = !finalQuery.equals(q) ? finalQuery : null;

        return searchLatencyTimer.record(() -> {
            try {
                java.util.Map<String, String> selectedFacets = allParams != null
                        ? allParams.entrySet().stream()
                            .filter(e -> e.getKey().startsWith("facet_"))
                            .collect(java.util.stream.Collectors.toMap(
                                e -> e.getKey().substring(6),
                                java.util.Map.Entry::getValue))
                        : java.util.Map.of();

                SearchRequest req = new SearchRequest();
                req.setQuery(finalQuery);
                req.setMode(mode);
                req.setCategory(category);
                req.setBrand(brand);
                req.setMinPrice(minPrice);
                req.setMaxPrice(maxPrice);
                req.setPage(page);
                req.setSize(effectiveSize);
                req.setSelectedFacets(selectedFacets);
                req.setSessionId(sessionId);
                req.setMinRating(minRating);
                req.setAutoFilters(autoFilters);
                req.setSort(sortOrder);

                SearchResponse response = searchService.search(req);
                if (rewrittenQuery != null) {
                    response.setOriginalQuery(q);
                    response.setRewrittenQuery(rewrittenQuery);
                }

                // NR-59: the original result count, captured before recovery may
                // replace `response` with a retry — search_events (zero-result-rate,
                // latency) always reflects what the ORIGINAL query actually did, not
                // what the user ends up seeing after a silent substitution.
                long originalTotal = response.getTotal();
                String suggestedQuery = null;
                boolean recovered = false;

                if (originalTotal == 0 && !finalQuery.trim().equals("*")) {
                    suggestedQuery = fetchZeroResultRecoverySuggestion(finalQuery);
                    if (suggestedQuery != null && !suggestedQuery.isBlank()) {
                        try {
                            SearchRequest retryReq = new SearchRequest();
                            retryReq.setQuery(suggestedQuery);
                            retryReq.setMode(mode);
                            retryReq.setCategory(category);
                            retryReq.setBrand(brand);
                            retryReq.setMinPrice(minPrice);
                            retryReq.setMaxPrice(maxPrice);
                            retryReq.setSort(sortOrder);
                            retryReq.setPage(page);
                            retryReq.setSize(effectiveSize);
                            retryReq.setSelectedFacets(selectedFacets);
                            retryReq.setSessionId(sessionId);
                            retryReq.setMinRating(minRating);
                            retryReq.setAutoFilters(autoFilters);

                            SearchResponse retryResponse = searchService.search(retryReq);
                            if (retryResponse.getTotal() > 0) {
                                retryResponse.setRecoveredQuery(suggestedQuery);
                                retryResponse.setRecovered(true);
                                response = retryResponse;
                                recovered = true;
                            }
                        } catch (Exception re) {
                            log.debug("Zero-result recovery retry failed for query='{}': {}", finalQuery, re.getMessage());
                        }
                    }
                }

                // Track all search events (async, non-blocking)
                try {
                    java.net.http.HttpClient httpClient = java.net.http.HttpClient.newHttpClient();
                    // NR-36: facet usage reporting needs to know which facets were
                    // active on this search. brand/category are dedicated top-level
                    // params (not part of the generic facet_* map above) but are
                    // themselves facets from a usage-reporting point of view, so fold
                    // them in here alongside the generic selections.
                    Map<String, String> facetsForTracking = new HashMap<>(selectedFacets);
                    if (brand != null && !brand.isBlank()) facetsForTracking.put("brand", brand);
                    if (category != null && !category.isBlank()) facetsForTracking.put("category", category);

                    Map<String, Object> seBody = new HashMap<>();
                    seBody.put("query", finalQuery);
                    seBody.put("resultCount", originalTotal);
                    seBody.put("mode", mode);
                    seBody.put("tookMs", response.getTookMs());
                    if (!facetsForTracking.isEmpty()) seBody.put("selectedFacets", facetsForTracking);
                    String seJson = new com.fasterxml.jackson.databind.ObjectMapper().writeValueAsString(seBody);
                    java.net.http.HttpRequest seReq = java.net.http.HttpRequest.newBuilder()
                        .uri(java.net.URI.create(nexarankBaseUrl + "/search-events"))
                        .header("Content-Type", "application/json")
                        .header("X-Tenant-Id", "default")
                        .header("X-Project-Id", "main")
                        .header("X-Api-Key", nexarankApiKey)
                        .POST(java.net.http.HttpRequest.BodyPublishers.ofString(seJson))
                        .build();
                    httpClient.sendAsync(seReq, java.net.http.HttpResponse.BodyHandlers.ofString());
                    // Also track zero results separately, now annotated (NR-59) with
                    // whatever recovery attempt just ran above.
                    if (originalTotal == 0) {
                        Map<String, Object> zrBody = new HashMap<>();
                        zrBody.put("query", finalQuery);
                        zrBody.put("suggestedQuery", suggestedQuery);
                        zrBody.put("recovered", recovered);
                        String zrJson = new com.fasterxml.jackson.databind.ObjectMapper().writeValueAsString(zrBody);
                        java.net.http.HttpRequest zrReq = java.net.http.HttpRequest.newBuilder()
                            .uri(java.net.URI.create(nexarankBaseUrl + "/zero-results"))
                            .header("Content-Type", "application/json")
                            .header("X-Tenant-Id", "default")
                            .header("X-Project-Id", "main")
                            .header("X-Api-Key", nexarankApiKey)
                            .POST(java.net.http.HttpRequest.BodyPublishers.ofString(zrJson))
                            .build();
                        httpClient.sendAsync(zrReq, java.net.http.HttpResponse.BodyHandlers.ofString());
                    }
                } catch (Exception ze) {
                    log.debug("Failed to track search event: {}", ze.getMessage());
                }
                return ResponseEntity.ok(response);
            } catch (Exception e) {
                log.error("Search failed for query='{}': {}", finalQuery, e.getMessage(), e);
                return ResponseEntity.internalServerError()
                        .body(ErrorResponse.of("SEARCH_FAILED", "Search failed"));
            }
        });
    }

    /**
     * NR-59 — synchronous call (unlike the fire-and-forget search-events/
     * zero-results tracking above): the retry decision below depends on the
     * answer, so this has to block. Short timeout and a broad catch keep a
     * slow/unreachable nexarank-api from turning an already-empty search into
     * a slow one — worst case this just falls back to the plain empty result,
     * same as today.
     */
    private String fetchZeroResultRecoverySuggestion(String query) {
        try {
            java.net.http.HttpClient httpClient = java.net.http.HttpClient.newHttpClient();
            String reqJson = new com.fasterxml.jackson.databind.ObjectMapper()
                    .writeValueAsString(Map.of("query", query));
            java.net.http.HttpRequest req = java.net.http.HttpRequest.newBuilder()
                    .uri(java.net.URI.create(nexarankBaseUrl + "/suggestions/zero-result-recovery"))
                    .header("Content-Type", "application/json")
                    .header("X-Tenant-Id", "default")
                    .header("X-Project-Id", "main")
                    .header("X-Api-Key", nexarankApiKey)
                    .timeout(java.time.Duration.ofMillis(recoveryTimeoutMs))
                    .POST(java.net.http.HttpRequest.BodyPublishers.ofString(reqJson))
                    .build();
            java.net.http.HttpResponse<String> resp = httpClient.send(req, java.net.http.HttpResponse.BodyHandlers.ofString());
            if (resp.statusCode() != 200) return null;
            com.fasterxml.jackson.databind.JsonNode json =
                    new com.fasterxml.jackson.databind.ObjectMapper().readTree(resp.body());
            // NullNode.asText() returns the literal string "null", not Java null —
            // isNull() must be checked explicitly rather than relying on asText(default).
            com.fasterxml.jackson.databind.JsonNode node = json.get("suggestedQuery");
            return (node == null || node.isNull()) ? null : node.asText();
        } catch (Exception e) {
            log.debug("Zero-result recovery suggestion call failed for query='{}': {}", query, e.getMessage());
            return null;
        }
    }

    @PostMapping("/click")
    public ResponseEntity<?> recordClick(@RequestBody Map<String, Object> body) {
        try {
            String sessionId = (String) body.getOrDefault("sessionId", "anonymous");
            String query     = (String) body.get("query");
            String productId = (String) body.get("productId");
            String productTitle = (String) body.getOrDefault("productTitle", "");
            String variantId    = (String) body.get("variantId");
            int position     = body.containsKey("position")
                    ? ((Number) body.get("position")).intValue() : 0;

            if (query == null || productId == null) {
                return ResponseEntity.badRequest()
                        .body(ErrorResponse.of("BAD_REQUEST", "query and productId are required"));
            }

            clickEventProducer.publish(
                    ClickEvent.of(sessionId, query, productId, productTitle, position, variantId));

            return ResponseEntity.accepted().build();
        } catch (Exception e) {
            log.error("Failed to record click event", e);
            return ResponseEntity.internalServerError()
                    .body(ErrorResponse.of("CLICK_RECORD_FAILED", "Failed to record click"));
        }
    }

    @GetMapping("/ask")
    public ResponseEntity<?> ask(
            @RequestParam String q,
            @RequestParam(defaultValue = "hybrid") String mode,
            @RequestParam(required = false) String category,
            @RequestParam(required = false) Double minPrice,
            @RequestParam(required = false) Double maxPrice,
            @RequestParam(defaultValue = "false") boolean compare,
            @RequestParam(defaultValue = "true") boolean autoFilters
    ) {
        if (q == null || q.isBlank()) {
            return ResponseEntity.badRequest()
                    .body(ErrorResponse.of("BAD_REQUEST", "Query parameter 'q' is required"));
        }

        try {
            // NR-209: send the shopper's own question to search (and so to NexaRank),
            // not a local LLM expansion of it. NexaRank's FILTER_EXTRACTION turns
            // "under $100" into a real price filter, and merch rules match what the
            // shopper actually typed instead of a model-generated keyword list —
            // which also drifted off-topic ("waterproof socks" for a boots question).
            // The old local rewrite is kept behind ask.local-rewrite for comparison.
            String searchQuery = askLocalRewrite ? queryRewriteService.rewrite(q) : q;
            log.info("Ask: question='{}' -> searchQuery='{}'", q, searchQuery);

            SearchRequest req = new SearchRequest();
            req.setQuery(searchQuery);
            req.setMode(mode);
            req.setCategory(category);
            req.setMinPrice(minPrice);
            req.setMaxPrice(maxPrice);
            req.setPage(0);
            req.setSize(10);
            req.setAutoFilters(autoFilters);

            SearchResponse searchResponse = searchService.search(req);

            List<SearchResponse.SearchHit> hits = searchResponse.getHits();
            boolean doCompare = compare && hits.size() > 1;
            // NR-215: key on the products the answer is built from (top 5 for
            // compare, top 8 for answer — what RagService actually sends).
            List<String> answerIds = hits.stream()
                    .limit(doCompare ? 5 : 8)
                    .map(SearchResponse.SearchHit::getProductId)
                    .toList();
            String ragCacheKey = CacheService.ragKey(q, doCompare, answerIds);
            String answer = cacheService.getRagAnswer(ragCacheKey);
            boolean fromCache = answer != null;
            boolean answerOk = true;

            if (!fromCache) {
                RagService.RagResult rag = doCompare
                        ? ragService.compare(hits)
                        : ragService.answer(q, hits);
                answer = rag.text();
                answerOk = rag.ok();
                // NR-213: never cache a failure — it would be served to everyone
                // asking the same thing for the whole TTL, even after recovery.
                if (answerOk) cacheService.putRagAnswer(ragCacheKey, answer);
            }

            Map<String, Object> result = new HashMap<>();
            result.put("question", q);
            result.put("answer", answer);
            result.put("mode", compare ? "comparison" : "answer");
            result.put("cached", fromCache);
            result.put("answerOk", answerOk);
            result.put("products", searchResponse.getHits());
            result.put("total", searchResponse.getTotal());
            result.put("tookMs", searchResponse.getTookMs());
            result.put("appliedFilters", searchResponse.getAppliedFilters());
            result.put("autoFiltersRelaxed", searchResponse.isAutoFiltersRelaxed());

            return ResponseEntity.ok(result);

        } catch (Exception e) {
            log.error("Ask failed for question='{}': {}", q, e.getMessage(), e);
            return ResponseEntity.internalServerError()
                    .body(ErrorResponse.of("ASK_FAILED", "Ask failed"));
        }
    }

    /** NR-245 request body. {@code compare} is optional (default false). */
    public record AskAnswerBody(String question, List<String> productIds, Boolean compare) {}

    /**
     * NR-245: Ask AI about products the caller already has (e.g. from a search it
     * just ran). No second search and no NexaRank enrich — unlike {@code GET /ask}.
     */
    @PostMapping("/ask/answer")
    public ResponseEntity<?> askAnswer(@RequestBody(required = false) AskAnswerBody body) {
        if (body == null) {
            return ResponseEntity.badRequest().body(ErrorResponse.of("BAD_REQUEST", "a JSON body is required"));
        }
        try {
            var r = askAnswerService.answer(body.question(), body.productIds(), Boolean.TRUE.equals(body.compare()));
            Map<String, Object> result = new HashMap<>();
            result.put("question", r.question());
            result.put("answer", r.answer());
            result.put("answerOk", r.answerOk());
            result.put("cached", r.cached());
            result.put("mode", r.mode());
            result.put("productIds", r.productIds());
            return ResponseEntity.ok(result);
        } catch (AskAnswerService.InvalidAskRequestException e) {
            return ResponseEntity.badRequest().body(ErrorResponse.of("BAD_REQUEST", e.getMessage()));
        } catch (Exception e) {
            log.error("Ask by IDs failed: {}", e.getMessage(), e);
            return ResponseEntity.internalServerError().body(ErrorResponse.of("ASK_FAILED", "Ask failed"));
        }
    }

    /**
     * NR-232: several products in one call (one Elasticsearch multi-get), in the order
     * asked, unknown IDs left out. Lets a GraphQL BFF batch N product lookups into one
     * request instead of N calls to {@code /products/{id}} (the N+1 problem).
     */
    @GetMapping("/products")
    public ResponseEntity<?> getProducts(@RequestParam(required = false) String ids) {
        try {
            var list = AskAnswerService.parseBatchIds(ids);
            var hits = searchService.getByIds(list);
            log.info("Batch product lookup: requested={} found={}", list.size(), hits.size());
            return ResponseEntity.ok(Map.of("products", hits));
        } catch (AskAnswerService.InvalidAskRequestException e) {
            return ResponseEntity.badRequest().body(ErrorResponse.of("BAD_REQUEST", e.getMessage()));
        } catch (Exception e) {
            log.error("Batch product lookup failed: {}", e.getMessage(), e);
            return ResponseEntity.internalServerError().body(ErrorResponse.of("LOOKUP_FAILED", "Product lookup failed"));
        }
    }

    @GetMapping("/products/{id}")
    public ResponseEntity<?> getProduct(@PathVariable String id) {
        try {
            var hit = searchService.getById(id);
            if (hit == null) return ResponseEntity.status(404)
                    .body(ErrorResponse.of("PRODUCT_NOT_FOUND", "Product not found: " + id));
            return ResponseEntity.ok(hit);
        } catch (Exception e) {
            log.error("Product lookup failed for id='{}': {}", id, e.getMessage(), e);
            return ResponseEntity.internalServerError()
                    .body(ErrorResponse.of("LOOKUP_FAILED", "Product lookup failed"));
        }
    }
}
