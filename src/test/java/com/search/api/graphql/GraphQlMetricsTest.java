// Copyright (c) 2026 Anup Ranjan. Licensed under Apache 2.0 (https://www.apache.org/licenses/LICENSE-2.0)
package com.search.api.graphql;

import graphql.ErrorType;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;
import org.springframework.graphql.ResponseError;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** NR-238: same classes as the BFF's classifyResponse() (test/metrics.test.ts). */
class GraphQlMetricsTest {

    @Test
    void classifiesLikeTheBff() {
        assertThat(GraphQlMetrics.classify(List.of())).isEqualTo("ok");
        assertThat(GraphQlMetrics.classify(List.of("BAD_USER_INPUT", "QUERY_TOO_COMPLEX"))).isEqualTo("client_error");
        assertThat(GraphQlMetrics.classify(List.of("BAD_USER_INPUT", "AI_TIMEOUT"))).isEqualTo("upstream_error");
        assertThat(GraphQlMetrics.classify(List.of("UPSTREAM_ERROR"))).isEqualTo("upstream_error");
        assertThat(GraphQlMetrics.classify(List.of("INTERNAL_ERROR"))).isEqualTo("other_error");
    }

    @Test
    void codeFromExtensionsOrClassification() {
        assertThat(GraphQlMetrics.codeOf(error(Map.of("code", "AI_UNAVAILABLE"), ErrorType.DataFetchingException))).isEqualTo("AI_UNAVAILABLE");
        assertThat(GraphQlMetrics.codeOf(error(Map.of(), ErrorType.ValidationError))).isEqualTo("GRAPHQL_VALIDATION_FAILED");
        assertThat(GraphQlMetrics.codeOf(error(null, ErrorType.InvalidSyntax))).isEqualTo("GRAPHQL_PARSE_FAILED");
        assertThat(GraphQlMetrics.codeOf(error(Map.of(), ErrorType.DataFetchingException))).isEqualTo("INTERNAL_ERROR");
    }

    @Test
    void countsErrorsAndOneResponse() {
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        GraphQlMetrics metrics = new GraphQlMetrics(registry);
        metrics.record(List.of("AI_TIMEOUT", "BAD_USER_INPUT"));
        metrics.record(List.of());
        assertThat(registry.get("searchx.graphql.errors").tag("code", "AI_TIMEOUT").counter().count()).isEqualTo(1.0);
        assertThat(registry.get("searchx.graphql.responses").tag("result", "upstream_error").counter().count()).isEqualTo(1.0);
        assertThat(registry.get("searchx.graphql.responses").tag("result", "ok").counter().count()).isEqualTo(1.0);
    }

    private static ResponseError error(Map<String, Object> ext, ErrorType type) {
        ResponseError e = mock(ResponseError.class);
        when(e.getExtensions()).thenReturn(ext);
        when(e.getErrorType()).thenReturn(type);
        return e;
    }
}
