// Copyright (c) 2026 Anup Ranjan. Licensed under Apache 2.0 (https://www.apache.org/licenses/LICENSE-2.0)
package com.search.api.graphql;

import graphql.ErrorClassification;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import org.springframework.graphql.ResponseError;
import org.springframework.graphql.server.WebGraphQlInterceptor;
import org.springframework.graphql.server.WebGraphQlRequest;
import org.springframework.graphql.server.WebGraphQlResponse;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Mono;

import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * NR-238 (mirror of the BFF's bff_graphql_errors_total / bff_graphql_responses_total, NR-233):
 * GraphQL answers HTTP 200 for most failures, so HTTP metrics miss them. Spring's built-in
 * {@code graphql_request_*} / {@code graphql_datafetcher_*} metrics know SUCCESS/ERROR per field, but
 * not our codes (UPSTREAM_ERROR, AI_TIMEOUT, QUERY_TOO_COMPLEX, ...). This interceptor sees every
 * response on its way out — including ones refused before execution — and counts:
 * <ul>
 *   <li>{@code searchx_graphql_errors_total{code}}: every entry in {@code errors};</li>
 *   <li>{@code searchx_graphql_responses_total{result}}: one per response, worst kind wins.</li>
 * </ul>
 * Codes and result classes are the BFF's, so one dashboard/alert works for both tracks.
 */
@Component
public class GraphQlMetrics implements WebGraphQlInterceptor {

    private static final Pattern UPSTREAM = Pattern.compile("^(UPSTREAM_|CONTENT_).*|^AI_(TIMEOUT|UNAVAILABLE)$");
    private static final Pattern CLIENT = Pattern.compile(
            "^(BAD_USER_INPUT|GRAPHQL_VALIDATION_FAILED|GRAPHQL_PARSE_FAILED|QUERY_TOO_COMPLEX|AI_RATE_LIMITED|RATE_LIMITED)$");

    private final MeterRegistry registry;

    public GraphQlMetrics(MeterRegistry registry) {
        this.registry = registry;
    }

    @Override
    public Mono<WebGraphQlResponse> intercept(WebGraphQlRequest request, Chain chain) {
        return chain.next(request).doOnNext(response ->
                record(response.getErrors().stream().map(GraphQlMetrics::codeOf).toList()));
    }

    void record(List<String> codes) {
        for (String code : codes) {
            Counter.builder("searchx.graphql.errors").description("Entries in GraphQL errors, by extensions.code")
                    .tag("code", code).register(registry).increment();
        }
        Counter.builder("searchx.graphql.responses").description("GraphQL responses, by the worst kind of error they carried")
                .tag("result", classify(codes)).register(registry).increment();
    }

    /** Our errors carry extensions.code; graphql-java's own (parse/validation) only a classification. */
    static String codeOf(ResponseError error) {
        Map<String, Object> ext = error.getExtensions();
        if (ext != null && ext.get("code") instanceof String code && !code.isBlank()) return code;
        ErrorClassification type = error.getErrorType();
        String name = type == null ? "" : type.toString();
        return switch (name) {
            case "ValidationError" -> "GRAPHQL_VALIDATION_FAILED";
            case "InvalidSyntax" -> "GRAPHQL_PARSE_FAILED";
            default -> "INTERNAL_ERROR";
        };
    }

    static String classify(List<String> codes) {
        if (codes.isEmpty()) return "ok";
        if (codes.stream().anyMatch(c -> UPSTREAM.matcher(c).matches())) return "upstream_error";
        if (codes.stream().allMatch(c -> CLIENT.matcher(c).matches())) return "client_error";
        return "other_error";
    }
}
