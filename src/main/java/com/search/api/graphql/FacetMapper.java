// Copyright (c) 2026 Anup Ranjan. Licensed under Apache 2.0 (https://www.apache.org/licenses/LICENSE-2.0)
package com.search.api.graphql;

import com.search.api.graphql.GraphQlTypes.Facet;
import com.search.api.graphql.GraphQlTypes.FacetRange;
import com.search.api.graphql.GraphQlTypes.FacetValue;
import com.search.api.graphql.GraphQlTypes.RangeFacet;
import com.search.api.graphql.GraphQlTypes.TermsFacet;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * search-api's facets are a map keyed by Elasticsearch field ("brand.keyword" -> {facetType,
 * displayLabel, buckets}). Turn that into the typed list the schema promises, with client-friendly
 * field names ("brand") that match SearchFilters. Same rules as the BFF's parseFacets():
 * unknown facet types (e.g. BOOLEAN) and malformed buckets are skipped, not fatal.
 */
final class FacetMapper {

    private FacetMapper() {}

    static List<Facet> map(Map<String, Object> raw) {
        if (raw == null) return List.of();
        List<Facet> out = new ArrayList<>();
        for (Map.Entry<String, Object> e : raw.entrySet()) {
            if (!(e.getValue() instanceof Map<?, ?> facet)) continue;
            String field = (facet.get("fieldName") instanceof String s ? s : e.getKey()).replaceFirst("\\.keyword$", "");
            String label = facet.get("displayLabel") instanceof String s && !s.isBlank() ? s : field;
            List<?> buckets = facet.get("buckets") instanceof List<?> l ? l : List.of();
            Object type = facet.get("facetType");
            if ("TERMS".equals(type)) {
                List<FacetValue> values = new ArrayList<>();
                for (Object o : buckets) {
                    if (!(o instanceof Map<?, ?> b)) continue;
                    // count is Int! in the schema: a bucket without a count (showCount=false) is skipped,
                    // exactly as the BFF does.
                    if (b.get("value") instanceof String v && b.get("count") instanceof Number n) {
                        values.add(new FacetValue(v, label(v), n.intValue()));
                    }
                }
                out.add(new TermsFacet(field, label, values));
            } else if ("RANGE".equals(type)) {
                List<FacetRange> ranges = new ArrayList<>();
                for (Object o : buckets) {
                    if (!(o instanceof Map<?, ?> b)) continue;
                    ranges.add(new FacetRange(num(b.get("from")), num(b.get("to")),
                            b.get("count") instanceof Number n ? n.intValue() : null));
                }
                out.add(new RangeFacet(field, label, ranges));
            }
        }
        return out;
    }

    private static String label(String value) {
        String cleaned = CategoryValues.clean(value);
        return cleaned == null ? value : cleaned;
    }

    private static Double num(Object o) {
        return o instanceof Number n ? n.doubleValue() : null;
    }
}
