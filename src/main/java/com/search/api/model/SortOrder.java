// Copyright (c) 2026 Anup Ranjan. Licensed under Apache 2.0 (https://www.apache.org/licenses/LICENSE-2.0)
package com.search.api.model;

import java.util.Arrays;
import java.util.Locale;
import java.util.stream.Collectors;

/**
 * NR-247: server-side result order for GET /api/v1/search?sort=.
 *
 * Anything but RELEVANT re-orders the <em>top relevant set</em> (see ResultSorter), not
 * every keyword match: the keyword query is loose (any word, fuzzy), so "rain jacket"
 * matches ~7,900 products and the cheapest of those are free mobile games.
 * Category browsing (q=*) has no relevance, so there the whole filtered set is sorted.
 */
public enum SortOrder {
    RELEVANT("relevant"),
    PRICE_ASC("price_asc"),
    PRICE_DESC("price_desc"),
    RATING("rating"),
    RECOMMENDED("recommended");

    private final String param;

    SortOrder(String param) { this.param = param; }

    public String param() { return param; }

    public boolean isRelevance() { return this == RELEVANT; }

    /** Parses the query parameter; null/blank means RELEVANT. Throws with a client-safe message. */
    public static SortOrder parse(String raw) {
        if (raw == null || raw.isBlank()) return RELEVANT;
        String v = raw.trim().toLowerCase(Locale.ROOT);
        for (SortOrder s : values()) if (s.param.equals(v)) return s;
        if (v.equals("bestseller")) {
            throw new IllegalArgumentException(
                    "sort=bestseller is not available: the catalogue has no rating counts");
        }
        throw new IllegalArgumentException("sort must be one of: " + Arrays.stream(values())
                .map(SortOrder::param).collect(Collectors.joining(", ")));
    }
}
