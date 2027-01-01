// Copyright (c) 2026 Anup Ranjan. Licensed under Apache 2.0 (https://www.apache.org/licenses/LICENSE-2.0)
package com.search.api.graphql;

/**
 * The AI part of a search failed. Thrown from the nullable {@code askAi} field, so only that field
 * becomes null: products and facets are still returned (partial result, HTTP 200).
 * Codes match the BFF: AI_UNAVAILABLE, AI_TIMEOUT.
 */
public class GraphQlAiException extends RuntimeException {

    private final String code;

    public GraphQlAiException(String code, String message, Throwable cause) {
        super(message, cause);
        this.code = code;
    }

    public String getCode() { return code; }
}
