// Copyright (c) 2026 Anup Ranjan. Licensed under Apache 2.0 (https://www.apache.org/licenses/LICENSE-2.0)
package com.search.api.graphql;

import com.search.api.graphql.GraphQlTypes.AiAnswer;
import com.search.api.graphql.GraphQlTypes.SearchFilters;
import com.search.api.graphql.GraphQlTypes.SearchPage;
import com.search.api.model.SearchRequest;
import com.search.api.model.SearchResponse;
import com.search.api.model.SearchResponse.SearchHit;
import com.search.api.model.SortOrder;
import com.search.api.service.AskAnswerService;
import com.search.api.service.SearchService;
import org.dataloader.DataLoader;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.graphql.data.method.annotation.Argument;
import org.springframework.graphql.data.method.annotation.QueryMapping;
import org.springframework.graphql.data.method.annotation.SchemaMapping;
import org.springframework.stereotype.Controller;

import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * NR-235: the GraphQL {@code search} query, the Spring mirror of searchx-bff's NR-230 resolver.
 *
 * <p>Schema-first, like the Node track: {@code resources/graphql/searchx.graphqls} is the contract and
 * these methods supply the data. Spring finds them by name — {@code @QueryMapping search} is
 * {@code Query.search}, {@code @SchemaMapping(typeName = "Product") id} is {@code Product.id}. Fields
 * whose names match a getter (title, brand, price, rating, total) need no method at all: Spring's
 * default data fetcher reads the property, just as GraphQL-JS's default resolver does in Node.
 *
 * <p>Difference from the BFF: this calls {@link SearchService} in-process, not search-api's REST
 * endpoint over HTTP. That also means it skips what the REST controller does around the search
 * (zero-result recovery retry, search-event analytics) — see the NR-235 notes.
 *
 * <p>NR-236 (mirror of NR-231): shopper filters, typed facets, and {@code askAi} — a nested field that
 * only runs when the client selects it, after the search, using the products already found.
 */
@Controller
public class SearchGraphQlController {

    static final int MAX_QUERY_LENGTH = 200;
    static final int MAX_FIRST = 50;
    static final int DEFAULT_FIRST = 20; // same as the schema default and the storefront page size (NR-238 drift check)
    static final int MAX_FILTER_TEXT = 200;

    private final SearchService searchService;
    private final AskAnswerService askAnswerService;
    private final long askTimeoutMs;
    // One virtual thread per AI answer: waiting on the LLM costs no platform thread.
    private final ExecutorService askExecutor = Executors.newVirtualThreadPerTaskExecutor();

    public SearchGraphQlController(SearchService searchService, AskAnswerService askAnswerService,
                                   @Value("${graphql.ask-timeout-ms:30000}") long askTimeoutMs) {
        this.searchService = searchService;
        this.askAnswerService = askAnswerService;
        this.askTimeoutMs = askTimeoutMs;
    }

    /**
     * Query.search(query, first, filters). Node: {@code search: async (_parent, args) => ...}.
     * {@code first} is {@code Integer}: the schema says {@code Int = 20}, which is nullable, so a client
     * may send {@code first: null} explicitly (NR-235 finding: a Java {@code int} rejected that); null means the default, 20.
     */
    @QueryMapping
    public SearchPage search(@Argument String query, @Argument Integer first,
                             @Argument SearchFilters filters) throws Exception {
        String q = query.trim();
        if (q.isEmpty()) throw new GraphQlUserInputException("query must not be empty");
        if (q.length() > MAX_QUERY_LENGTH) {
            throw new GraphQlUserInputException("query must be at most " + MAX_QUERY_LENGTH + " characters");
        }
        int size = first == null ? DEFAULT_FIRST : first;
        if (size < 1 || size > MAX_FIRST) {
            throw new GraphQlUserInputException("first must be between 1 and " + MAX_FIRST);
        }

        SearchRequest req = new SearchRequest();
        req.setQuery(q);
        req.setMode("hybrid");
        req.setPage(0);
        req.setSize(size);
        req.setAutoFilters(true);           // same default as GET /api/v1/search
        req.setSort(SortOrder.parse(null)); // relevance
        applyFilters(req, filters);
        SearchResponse response;
        try {
            response = searchService.search(req);
        } catch (Exception e) {
            // In Node this was an UpstreamError from the HTTP call; here it's Elasticsearch/NexaRank
            // failing inside search-api. Either way the client gets a safe code, the log gets the cause.
            throw new GraphQlUpstreamException("search", e);
        }
        List<SearchHit> hits = response.getHits() == null ? List.of() : response.getHits();
        return new SearchPage(q, response.getTotal(), hits, FacetMapper.map(response.getFacets()));
    }

    /**
     * SearchResult.askAi — runs only if selected, after {@code search}, with its result as the parent.
     * Returning a CompletableFuture lets Spring wait without blocking, and gives us a timeout.
     * Any failure here nulls ONLY this nullable field: products and facets still come back (HTTP 200).
     */
    @SchemaMapping(typeName = "SearchResult", field = "askAi")
    public CompletableFuture<AiAnswer> askAi(SearchPage page, @Argument String question,
                                             @Argument Boolean compare) {
        boolean cmp = Boolean.TRUE.equals(compare);
        String qn = (question == null ? page.query() : question).trim();
        if (qn.length() < AskAnswerService.MIN_QUESTION || qn.length() > AskAnswerService.MAX_QUESTION) {
            throw new GraphQlUserInputException("askAi question must be " + AskAnswerService.MIN_QUESTION
                    + "–" + AskAnswerService.MAX_QUESTION + " characters");
        }
        List<String> ids = page.products().stream()
                .limit(cmp ? AskAnswerService.MAX_COMPARE_IDS : AskAnswerService.MAX_ANSWER_IDS)
                .map(SearchHit::getProductId)
                .toList();
        if (ids.isEmpty()) throw new GraphQlUserInputException("askAi needs at least one product in the results");
        if (cmp && ids.size() < 2) {
            throw new GraphQlUserInputException("askAi compare needs at least 2 products in the results");
        }

        return CompletableFuture
                .supplyAsync(() -> ask(qn, ids, cmp), askExecutor)
                .orTimeout(askTimeoutMs, TimeUnit.MILLISECONDS)
                .exceptionally(e -> {
                    Throwable cause = e instanceof CompletionException && e.getCause() != null ? e.getCause() : e;
                    if (cause instanceof GraphQlAiException ai) throw ai;
                    if (cause instanceof TimeoutException) {
                        // Note: the LLM call itself keeps running in the background; only we stop waiting.
                        throw new GraphQlAiException("AI_TIMEOUT", "the AI answer is taking too long", cause);
                    }
                    throw new GraphQlAiException("AI_UNAVAILABLE", "the AI answer is unavailable right now", cause);
                });
    }

    private AiAnswer ask(String question, List<String> ids, boolean compare) {
        AskAnswerService.Result r;
        try {
            r = askAnswerService.answer(question, ids, compare);
        } catch (AskAnswerService.InvalidAskRequestException e) {
            // e.g. the products vanished from the index between search and answer — not the shopper's fault.
            throw new GraphQlAiException("AI_UNAVAILABLE", "the AI answer is unavailable right now", e);
        } catch (Exception e) {
            throw new GraphQlAiException("AI_UNAVAILABLE", "the AI answer is unavailable right now", e);
        }
        // answerOk=false is a placeholder text ("Could not generate an answer"), never shown as an answer.
        if (!r.answerOk() || r.answer() == null || r.answer().isBlank()) {
            throw new GraphQlAiException("AI_UNAVAILABLE", "the AI answer is unavailable right now", null);
        }
        return new AiAnswer(r.answer(), r.productIds(), r.cached());
    }

    /**
     * Query.product(id). NR-237 step 2: no lookup here — just "I'll need product X". The DataLoader
     * (see {@link ProductBatchLoader}) collects every id asked for in this request and fetches them in
     * ONE Elasticsearch multi-get. Cart page with 4 aliases + a 3-ID list: 7 lookups → 1.
     */
    @QueryMapping
    public CompletableFuture<SearchHit> product(@Argument String id, DataLoader<String, SearchHit> products) {
        validId(id);
        return products.load(id);
    }

    /** Query.products(ids) — the same loader, so any mix of product/products in one request is one call. */
    @QueryMapping
    public CompletableFuture<List<SearchHit>> products(@Argument List<String> ids, DataLoader<String, SearchHit> products) {
        if (ids.isEmpty() || ids.size() > AskAnswerService.MAX_BATCH_IDS) {
            throw new GraphQlUserInputException("ids must have 1–" + AskAnswerService.MAX_BATCH_IDS + " entries");
        }
        ids.forEach(SearchGraphQlController::validId);
        return products.loadMany(ids); // same order as ids; null where missing
    }

    static void validId(String id) {
        if (!AskAnswerService.isValidId(id)) throw new GraphQlUserInputException("invalid product id");
    }

    /** Product.id — the schema says {@code id}, the data says {@code productId}. */
    @SchemaMapping(typeName = "Product", field = "id")
    public String id(SearchHit hit) {
        return hit.getProductId();
    }

    /** Product.category — unwraps the catalogue's malformed {@code {"element": "..."}} values, as the BFF does. */
    @SchemaMapping(typeName = "Product", field = "category")
    public String category(SearchHit hit) {
        return CategoryValues.clean(hit.getCategory());
    }

    /**
     * Product.priceLabel — a field with no property behind it: computed from {@code price}.
     * Missing and 0 both mean "no price" in this catalogue (same rule as the storefront card).
     */
    @SchemaMapping(typeName = "Product", field = "priceLabel")
    public String priceLabel(SearchHit hit) {
        return PriceLabels.of(hit.getPrice());
    }

    /** Same validation as the BFF's validFilters(). Shopper filters win over NexaRank's auto-filters. */
    static void applyFilters(SearchRequest req, SearchFilters f) {
        if (f == null) return;
        req.setBrand(text("brand", f.brand()));
        req.setCategory(text("category", f.category()));
        if (f.minPrice() != null) {
            if (f.minPrice() < 0) throw new GraphQlUserInputException("filters.minPrice must be ≥ 0");
            req.setMinPrice(f.minPrice());
        }
        if (f.maxPrice() != null) {
            double min = f.minPrice() == null ? 0 : f.minPrice();
            if (f.maxPrice() < min) throw new GraphQlUserInputException("filters.maxPrice must be ≥ minPrice (and ≥ 0)");
            req.setMaxPrice(f.maxPrice());
        }
        if (f.minRating() != null) {
            if (f.minRating() < 1 || f.minRating() > 5) {
                throw new GraphQlUserInputException("filters.minRating must be between 1 and 5");
            }
            req.setMinRating(f.minRating());
        }
    }

    private static String text(String name, String value) {
        if (value == null || value.isBlank()) return null;
        String v = value.trim();
        if (v.length() > MAX_FILTER_TEXT) {
            throw new GraphQlUserInputException("filters." + name + " must be at most " + MAX_FILTER_TEXT + " characters");
        }
        return v;
    }
}
