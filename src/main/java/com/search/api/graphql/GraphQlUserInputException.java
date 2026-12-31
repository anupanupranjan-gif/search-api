// Copyright (c) 2026 Anup Ranjan. Licensed under Apache 2.0 (https://www.apache.org/licenses/LICENSE-2.0)
package com.search.api.graphql;

/** A mistake in the client's arguments. Its message is safe to show; code {@code BAD_USER_INPUT}. */
public class GraphQlUserInputException extends RuntimeException {
    public GraphQlUserInputException(String message) {
        super(message);
    }
}
