// Copyright (c) 2026 Anup Ranjan. Licensed under Apache 2.0 (https://www.apache.org/licenses/LICENSE-2.0)
package com.search.api.service;

import co.elastic.clients.elasticsearch._types.SortOptions;
import co.elastic.clients.elasticsearch._types.SortOrder;
import com.search.api.model.SearchResponse.SearchHit;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.function.Function;

/**
 * NR-247: re-orders a relevance-ordered candidate list for a non-relevance sort.
 *
 * <ul>
 *   <li>price_asc / price_desc / rating: by the field; products without it go last in
 *       both directions; ties keep relevance order (stable sort).</li>
 *   <li>recommended: 0.6 × relevance + 0.4 × rating/5. Relevance is rank-based
 *       (1 for the first candidate, 0 for the last): BM25 and RRF scores aren't on a
 *       comparable scale across queries, ranks are.</li>
 * </ul>
 * Pure functions, no Spring, so they can be unit-tested directly.
 */
public final class ResultSorter {

    static final double RECOMMENDED_RELEVANCE_WEIGHT = 0.6;
    static final double RECOMMENDED_RATING_WEIGHT = 0.4;

    private ResultSorter() {}

    public static List<SearchHit> sort(List<SearchHit> relevanceOrdered, com.search.api.model.SortOrder order) {
        List<SearchHit> out = new ArrayList<>(relevanceOrdered);
        switch (order) {
            case RELEVANT -> { return out; }
            case PRICE_ASC -> out.sort(byField(SearchHit::getPrice, false));
            case PRICE_DESC -> out.sort(byField(SearchHit::getPrice, true));
            case RATING -> out.sort(byField(SearchHit::getRating, true));
            case RECOMMENDED -> {
                int n = out.size();
                double[] blended = new double[n];
                for (int i = 0; i < n; i++) {
                    double relevance = n == 1 ? 1.0 : 1.0 - (double) i / (n - 1);
                    Double rating = out.get(i).getRating();
                    double r = rating == null ? 0.0 : Math.max(0.0, Math.min(5.0, rating)) / 5.0;
                    blended[i] = RECOMMENDED_RELEVANCE_WEIGHT * relevance + RECOMMENDED_RATING_WEIGHT * r;
                }
                List<Integer> idx = new ArrayList<>();
                for (int i = 0; i < n; i++) idx.add(i);
                idx.sort((a, b) -> Double.compare(blended[b], blended[a])); // stable: ties keep rank
                List<SearchHit> ranked = new ArrayList<>(n);
                for (int i : idx) ranked.add(out.get(i));
                return ranked;
            }
        }
        return out;
    }

    /** Missing (null) values last in both directions; a free product (0.0) is a real price. */
    private static Comparator<SearchHit> byField(Function<SearchHit, Double> field, boolean descending) {
        return (a, b) -> {
            Double x = field.apply(a), y = field.apply(b);
            if (x == null && y == null) return 0;
            if (x == null) return 1;
            if (y == null) return -1;
            return descending ? Double.compare(y, x) : Double.compare(x, y);
        };
    }

    /**
     * Elasticsearch sort for category browsing (q=*), where the whole filtered set is
     * sorted in the engine and paging is exact. Ties: product id, so pages never overlap.
     * Empty list = no sort (index order, today's behaviour).
     */
    public static List<SortOptions> esSort(com.search.api.model.SortOrder order) {
        return switch (order) {
            case PRICE_ASC -> List.of(field("price", SortOrder.Asc), tieBreak());
            case PRICE_DESC -> List.of(field("price", SortOrder.Desc), tieBreak());
            // With no relevance score in a match-all query, recommended = best rated.
            case RATING, RECOMMENDED -> List.of(field("rating", SortOrder.Desc), tieBreak());
            case RELEVANT -> List.of();
        };
    }

    private static SortOptions field(String name, SortOrder dir) {
        return SortOptions.of(s -> s.field(f -> f.field(name).order(dir).missing("_last")));
    }

    private static SortOptions tieBreak() {
        return SortOptions.of(s -> s.field(f -> f.field("product_id.keyword").order(SortOrder.Asc)));
    }
}
