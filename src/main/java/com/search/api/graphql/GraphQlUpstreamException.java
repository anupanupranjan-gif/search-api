// Copyright (c) 2026 Anup Ranjan. Licensed under Apache 2.0 (https://www.apache.org/licenses/LICENSE-2.0)
package com.search.api.graphql;

/** A dependency (Elasticsearch, NexaRank) failed. The client gets a generic message; the cause is logged. */
public class GraphQlUpstreamException extends RuntimeException {
    private final String operation;

    public GraphQlUpstreamException(String operation, Throwable cause) {
        super(operation + " failed", cause);
        this.operation = operation;
    }

    public String getOperation() {
        return operation;
    }
}
