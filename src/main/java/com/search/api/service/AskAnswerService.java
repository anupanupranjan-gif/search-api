// Copyright (c) 2026 Anup Ranjan. Licensed under Apache 2.0 (https://www.apache.org/licenses/LICENSE-2.0)
package com.search.api.service;

import com.search.api.model.SearchResponse.SearchHit;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * NR-245: answer an Ask AI question about products the caller ALREADY has — the
 * ones on screen, or the ones a GraphQL {@code search} just returned — instead of
 * running a second search like {@code GET /ask} does.
 *
 * <p>No search, no NexaRank enrich: one Elasticsearch multi-get, then the same
 * {@link RagService} and the same NR-215 cache key as {@code GET /ask}, so both
 * endpoints share cached answers for the same question and products.
 */
@Service
public class AskAnswerService {

    private static final Logger log = LoggerFactory.getLogger(AskAnswerService.class);

    public static final int MIN_QUESTION = 3;
    public static final int MAX_QUESTION = 500;
    /** What RagService actually reads: top 8 for an answer, top 5 for a comparison. */
    public static final int MAX_ANSWER_IDS = 8;
    public static final int MAX_COMPARE_IDS = 5;
    private static final Pattern ID_FORMAT = Pattern.compile("[A-Za-z0-9_-]{1,64}");
    /** NR-232: most IDs one batch lookup ({@code GET /products?ids=}) accepts. */
    public static final int MAX_BATCH_IDS = 50;

    /** True when {@code id} has the catalogue's product ID shape. */
    public static boolean isValidId(String id) {
        return id != null && ID_FORMAT.matcher(id).matches();
    }

    /**
     * NR-232: parse {@code ids=a,b,c} for the batch lookup. Blank entries are ignored,
     * duplicates removed (first wins), order kept; 1..MAX_BATCH_IDS valid IDs required.
     */
    public static List<String> parseBatchIds(String csv) {
        LinkedHashSet<String> unique = new LinkedHashSet<>();
        if (csv != null) {
            for (String raw : csv.split(",")) {
                String id = raw.trim();
                if (id.isEmpty()) continue;
                if (!isValidId(id)) throw new InvalidAskRequestException("ids contains an invalid ID");
                unique.add(id);
            }
        }
        if (unique.isEmpty()) throw new InvalidAskRequestException("ids must not be empty");
        if (unique.size() > MAX_BATCH_IDS) throw new InvalidAskRequestException("at most " + MAX_BATCH_IDS + " ids");
        return List.copyOf(unique);
    }

    /** Loads products by ID in the given order, skipping unknown IDs. */
    @FunctionalInterface
    public interface ProductLookup {
        List<SearchHit> byIds(List<String> ids) throws Exception;
    }

    /** Invalid input; the message is safe to show to the caller. */
    public static class InvalidAskRequestException extends RuntimeException {
        public InvalidAskRequestException(String message) { super(message); }
    }

    public record Result(String question, String answer, boolean answerOk, boolean cached,
                         String mode, List<String> productIds) {}

    private final ProductLookup products;
    private final RagService ragService;
    private final CacheService cacheService;

    @Autowired
    public AskAnswerService(SearchService searchService, RagService ragService, CacheService cacheService) {
        this(searchService::getByIds, ragService, cacheService);
    }

    /** For tests: any product source. */
    public AskAnswerService(ProductLookup products, RagService ragService, CacheService cacheService) {
        this.products = products;
        this.ragService = ragService;
        this.cacheService = cacheService;
    }

    public Result answer(String question, List<String> productIds, boolean compare) throws Exception {
        String q = question == null ? "" : question.trim();
        if (q.length() < MIN_QUESTION || q.length() > MAX_QUESTION) {
            throw new InvalidAskRequestException("question must be " + MIN_QUESTION + "-" + MAX_QUESTION + " characters");
        }
        List<String> ids = validIds(productIds, compare);

        // One round trip; the lookup returns only the products that exist.
        List<SearchHit> loaded = products.byIds(ids);

        // Keep the caller's order even if a lookup implementation doesn't.
        Map<String, SearchHit> byId = new HashMap<>();
        for (SearchHit h : loaded) byId.put(h.getProductId(), h);
        List<SearchHit> hits = new ArrayList<>();
        for (String id : ids) {
            SearchHit h = byId.get(id);
            if (h != null) hits.add(h);
        }

        if (hits.isEmpty()) throw new InvalidAskRequestException("none of the given products exist");
        if (compare && hits.size() < 2) {
            throw new InvalidAskRequestException("at least 2 of the given products must exist to compare");
        }

        List<String> usedIds = hits.stream().map(SearchHit::getProductId).toList();
        String cacheKey = CacheService.ragKey(q, compare, usedIds);
        String cachedAnswer = cacheService.getRagAnswer(cacheKey);
        String mode = compare ? "comparison" : "answer";

        log.info("Ask by IDs: mode={} requested={} found={} cached={}", mode, ids.size(), usedIds.size(), cachedAnswer != null);
        if (cachedAnswer != null) {
            return new Result(q, cachedAnswer, true, true, mode, usedIds);
        }

        RagService.RagResult rag = compare ? ragService.compare(hits) : ragService.answer(q, hits);
        // NR-213: never cache a failure.
        if (rag.ok()) cacheService.putRagAnswer(cacheKey, rag.text());
        return new Result(q, rag.text(), rag.ok(), false, mode, usedIds);
    }

    private static List<String> validIds(List<String> productIds, boolean compare) {
        if (productIds == null || productIds.isEmpty()) {
            throw new InvalidAskRequestException("productIds must not be empty");
        }
        // Duplicates removed, first occurrence wins, order kept.
        LinkedHashSet<String> unique = new LinkedHashSet<>();
        for (String id : productIds) {
            if (!isValidId(id)) {
                throw new InvalidAskRequestException("productIds contains an invalid ID");
            }
            unique.add(id);
        }
        int max = compare ? MAX_COMPARE_IDS : MAX_ANSWER_IDS;
        if (unique.size() > max) {
            throw new InvalidAskRequestException("at most " + max + " productIds" + (compare ? " to compare" : ""));
        }
        if (compare && unique.size() < 2) {
            throw new InvalidAskRequestException("compare needs at least 2 productIds");
        }
        return List.copyOf(unique);
    }
}
