// Copyright (c) 2026 Anup Ranjan. Licensed under Apache 2.0 (https://www.apache.org/licenses/LICENSE-2.0)
package com.search.api.graphql;

import com.search.api.model.SearchRequest;
import com.search.api.model.SearchResponse;
import com.search.api.model.SearchResponse.SearchHit;
import com.search.api.model.SortOrder;
import com.search.api.service.SearchService;
import org.springframework.graphql.data.method.annotation.Argument;
import org.springframework.graphql.data.method.annotation.QueryMapping;
import org.springframework.graphql.data.method.annotation.SchemaMapping;
import org.springframework.stereotype.Controller;

import java.util.List;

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
 */
@Controller
public class SearchGraphQlController {

    static final int MAX_QUERY_LENGTH = 200;
    static final int MAX_FIRST = 50;

    private final SearchService searchService;

    public SearchGraphQlController(SearchService searchService) {
        this.searchService = searchService;
    }

    /** Query.search(query, first). Node: {@code search: async (_parent, args) => ...}. */
    @QueryMapping
    public SearchResponse search(@Argument String query, @Argument int first) throws Exception {
        String q = query.trim();
        if (q.isEmpty()) throw new GraphQlUserInputException("query must not be empty");
        if (q.length() > MAX_QUERY_LENGTH) {
            throw new GraphQlUserInputException("query must be at most " + MAX_QUERY_LENGTH + " characters");
        }
        if (first < 1 || first > MAX_FIRST) {
            throw new GraphQlUserInputException("first must be between 1 and " + MAX_FIRST);
        }

        SearchRequest req = new SearchRequest();
        req.setQuery(q);
        req.setMode("hybrid");
        req.setPage(0);
        req.setSize(first);
        req.setAutoFilters(true);           // same default as GET /api/v1/search
        req.setSort(SortOrder.parse(null)); // relevance
        try {
            return searchService.search(req);
        } catch (Exception e) {
            // In Node this was an UpstreamError from the HTTP call; here it's Elasticsearch/NexaRank
            // failing inside search-api. Either way the client gets a safe code, the log gets the cause.
            throw new GraphQlUpstreamException("search", e);
        }
    }

    /** SearchResult.products — the response calls the list "hits". */
    @SchemaMapping(typeName = "SearchResult", field = "products")
    public List<SearchHit> products(SearchResponse response) {
        return response.getHits() == null ? List.of() : response.getHits();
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
}
