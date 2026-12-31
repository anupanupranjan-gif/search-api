package com.search.api.service;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.search.api.model.SearchResponse;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Service;

import java.util.List;
import java.util.Map;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.concurrent.TimeUnit;

@Service
public class CacheService {

    private static final Logger log = LoggerFactory.getLogger(CacheService.class);

    private final StringRedisTemplate redis;
    private final ObjectMapper objectMapper = new ObjectMapper();

    @Value("${cache.search.ttl-seconds:300}")
    private long searchTtl;

    @Value("${cache.embedding.ttl-seconds:3600}")
    private long embeddingTtl;

    @Value("${cache.rag.ttl-seconds:600}")
    private long ragTtl;

    public CacheService(StringRedisTemplate redis) {
        this.redis = redis;
    }

    // ── Search results cache ──────────────────────────────────────────────────

    // appliedFilters (NR-209) is null on entries written before it existed — Jackson
    // leaves a missing record component null, so old entries still deserialize.
    public record CachedSearch(List<SearchResponse.SearchHit> hits, Map<String, Object> facets, long totalHits,
                               Map<String, Object> appliedFilters) {}

    public CachedSearch getSearchResults(String key) {
        try {
            String val = redis.opsForValue().get("search:" + key);
            if (val == null) return null;
            log.debug("Cache HIT search: {}", key);
            return objectMapper.readValue(val, CachedSearch.class);
        } catch (Exception e) {
            log.warn("Cache read error for search key {}: {}", key, e.getMessage());
            return null;
        }
    }

    public void putSearchResults(String key, List<SearchResponse.SearchHit> hits, Map<String, Object> facets, long totalHits,
                                 Map<String, Object> appliedFilters) {
        try {
            String val = objectMapper.writeValueAsString(new CachedSearch(hits, facets, totalHits, appliedFilters));
            redis.opsForValue().set("search:" + key, val, searchTtl, TimeUnit.SECONDS);
            log.debug("Cache SET search: {} (TTL {}s)", key, searchTtl);
        } catch (Exception e) {
            log.warn("Cache write error for search key {}: {}", key, e.getMessage());
        }
    }

    // ── Embedding vector cache ────────────────────────────────────────────────

    public float[] getEmbedding(String text) {
        try {
            String val = redis.opsForValue().get("emb:" + text.hashCode());
            if (val == null) return null;
            log.debug("Cache HIT embedding: {}", text.substring(0, Math.min(30, text.length())));
            List<Double> list = objectMapper.readValue(val, new TypeReference<List<Double>>() {});
            float[] arr = new float[list.size()];
            for (int i = 0; i < list.size(); i++) arr[i] = list.get(i).floatValue();
            return arr;
        } catch (Exception e) {
            log.warn("Cache read error for embedding: {}", e.getMessage());
            return null;
        }
    }

    public void putEmbedding(String text, float[] vector) {
        try {
            float[] v = vector;
            java.util.List<Float> list = new java.util.ArrayList<>(v.length);
            for (float f : v) list.add(f);
            String val = objectMapper.writeValueAsString(list);
            redis.opsForValue().set("emb:" + text.hashCode(), val, embeddingTtl, TimeUnit.SECONDS);
        } catch (Exception e) {
            log.warn("Cache write error for embedding: {}", e.getMessage());
        }
    }

    // ── RAG answer cache ──────────────────────────────────────────────────────

    /**
     * NR-215: an answer depends only on the question, answer-vs-compare, and the
     * exact products handed to the LLM. Keying on those product IDs (instead of
     * the request params) covers category, price, mode, autoFilters, merch rules
     * and tenant without listing each one, and can't serve an answer about a
     * different set of products. SHA-256 instead of String.hashCode() to avoid
     * 32-bit collisions between unrelated questions.
     */
    public static String ragKey(String question, boolean compare, List<String> productIds) {
        String raw = "v2|" + (compare ? "compare" : "answer") + "|" + question.trim()
                + "|" + String.join(",", productIds);
        try {
            byte[] d = MessageDigest.getInstance("SHA-256").digest(raw.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(d);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    public String getRagAnswer(String key) {
        try {
            String val = redis.opsForValue().get("rag:" + key);
            if (val != null) log.info("Cache HIT RAG: {}", key.substring(0, 12));
            return val;
        } catch (Exception e) {
            log.warn("Cache read error for RAG key: {}", e.getMessage());
            return null;
        }
    }

    public void putRagAnswer(String key, String answer) {
        try {
            redis.opsForValue().set("rag:" + key, answer, ragTtl, TimeUnit.SECONDS);
        } catch (Exception e) {
            log.warn("Cache write error for RAG key: {}", e.getMessage());
        }
    }

    // ── Cache key builders ────────────────────────────────────────────────────

    public String searchKey(String q, String mode, String category, String brand,
                            Double minPrice, Double maxPrice, Double minRating, boolean autoFilters,
                            int page, String facetSignature, String rulesVersion, String sort) {
        // NR-247: sort is part of the key — a price-sorted page must never be served
        // for a relevance request (or the other way round).
        return String.format("%s:%s:%s:%s:%s:%s:%s:%s:%s:%d:%s:%s",
                q, mode, sort != null ? sort : "relevant",
                category != null ? category : "",
                brand != null ? brand : "",
                minPrice != null ? minPrice : "",
                maxPrice != null ? maxPrice : "",
                minRating != null ? minRating : "",
                autoFilters ? "auto" : "noauto",
                page,
                facetSignature != null ? facetSignature : "",
                rulesVersion != null ? rulesVersion : "").hashCode() + "";
    }

    // ── Rules cache-invalidation signal ───────────────────────────────────────
    // A cheap counter bumped by nexarank-api on every rule mutation (create,
    // approve, promote, demote, toggle, etc). Folding it into the search cache key
    // lets a rule change invalidate cached queries immediately without search-api
    // having to call the expensive /rules/enrich pipeline (LLM rewrite, rule
    // matching) on every request just to detect staleness — see NR-100 for the
    // same pattern applied to facet config.

    public String getRulesVersion(String tenantId, String projectId) {
        try {
            String v = redis.opsForValue().get("rules:version:" + tenantId + ":" + projectId);
            return v != null ? v : "0";
        } catch (Exception e) {
            log.warn("Cache read error for rules version: {}", e.getMessage());
            return "0";
        }
    }

    // ── Stats ─────────────────────────────────────────────────────────────────

    public long getKeyCount(String prefix) {
        try {
            var keys = redis.keys(prefix + "*");
            return keys != null ? keys.size() : 0;
        } catch (Exception e) {
            return -1;
        }
    }
}
