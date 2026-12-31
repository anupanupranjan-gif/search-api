// Copyright (c) 2026 Anup Ranjan. Licensed under Apache 2.0 (https://www.apache.org/licenses/LICENSE-2.0)
package com.search.api.graphql;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

/**
 * The catalogue has malformed category values: the literal string {@code {"element": "Sports & Outdoors"}}
 * instead of {@code Sports & Outdoors} (an indexer bug). Same rule as searchx-bff's {@code cleanCategory}:
 * unwrap it, blank → null, anything unparseable is returned as it is.
 */
final class CategoryValues {

    private static final ObjectMapper JSON = new ObjectMapper();

    private CategoryValues() {}

    static String clean(String raw) {
        if (raw == null) return null;
        String s = raw.trim();
        if (s.isEmpty()) return null;
        if (!s.startsWith("{")) return s;
        try {
            JsonNode element = JSON.readTree(s).get("element");
            String inner = element != null && element.isTextual() ? element.asText().trim() : "";
            return inner.isEmpty() ? null : inner;
        } catch (Exception e) {
            return s;
        }
    }
}
