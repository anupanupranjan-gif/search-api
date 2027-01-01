// Copyright (c) 2026 Anup Ranjan. Licensed under Apache 2.0 (https://www.apache.org/licenses/LICENSE-2.0)
package com.search.api.graphql;

import com.search.api.model.SearchResponse.SearchHit;

import java.util.List;

/**
 * NR-236: Java types behind the GraphQL schema types that have no REST model of their own.
 * Records work with graphql-java's default data fetcher: field {@code total} reads {@code total()}.
 * Node: these were plain TypeScript interfaces in searchApi.ts.
 */
final class GraphQlTypes {

    private GraphQlTypes() {}

    /**
     * What Query.search returns and what the fields under SearchResult receive as their parent.
     * It carries the query so that {@code askAi} can default its question to it without a second
     * search (Node: {@code SearchParent extends SearchResult { query }}).
     */
    record SearchPage(String query, long total, List<SearchHit> products, List<Facet> facets) {}

    /** input SearchFilters — Spring binds the GraphQL input object to this record (@Argument). */
    record SearchFilters(String brand, String category, Double minPrice, Double maxPrice, Double minRating) {}

    /**
     * interface Facet. Spring resolves which concrete GraphQL type an object is by its simple
     * class name (TermsFacet, RangeFacet) — Node needed an explicit {@code __resolveType}.
     */
    sealed interface Facet permits TermsFacet, RangeFacet {
        String field();
        String label();
    }

    record TermsFacet(String field, String label, List<FacetValue> values) implements Facet {}

    record FacetValue(String value, String label, int count) {}

    record RangeFacet(String field, String label, List<FacetRange> ranges) implements Facet {}

    record FacetRange(Double from, Double to, Integer count) {}

    record AiAnswer(String text, List<String> productIds, boolean cached) {}
}
