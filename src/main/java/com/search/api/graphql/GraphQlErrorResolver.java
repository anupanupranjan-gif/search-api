// Copyright (c) 2026 Anup Ranjan. Licensed under Apache 2.0 (https://www.apache.org/licenses/LICENSE-2.0)
package com.search.api.graphql;

import graphql.GraphQLError;
import graphql.GraphqlErrorBuilder;
import graphql.schema.DataFetchingEnvironment;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.graphql.execution.DataFetcherExceptionResolverAdapter;
import org.springframework.graphql.execution.ErrorType;
import org.springframework.stereotype.Component;

import java.util.Map;

/**
 * Turns exceptions from GraphQL controllers into client errors with the same {@code extensions.code}
 * values as searchx-bff (BAD_USER_INPUT, UPSTREAM_ERROR), so clients can't tell which track answered.
 *
 * <p>Node/Yoga: throw a {@code GraphQLError} to show its message; anything else is masked as
 * "Unexpected error.". Spring: an exception no resolver handles becomes {@code INTERNAL_ERROR} with a
 * generic message — returning {@code null} here leaves it to that default, so unknown bugs stay masked.
 */
@Component
public class GraphQlErrorResolver extends DataFetcherExceptionResolverAdapter {

    private static final Logger log = LoggerFactory.getLogger(GraphQlErrorResolver.class);

    @Override
    protected GraphQLError resolveToSingleError(Throwable ex, DataFetchingEnvironment env) {
        if (ex instanceof java.util.concurrent.CompletionException && ex.getCause() != null) {
            ex = ex.getCause(); // failures from CompletableFuture-returning fields (askAi) arrive wrapped
        }
        if (ex instanceof GraphQlAiException ai) {
            Throwable cause = ai.getCause();
            log.error("graphql ai_error code={} error={}", ai.getCode(),
                    cause == null ? "no answer" : cause.getClass().getSimpleName() + ": " + cause.getMessage());
            return error(env, ai.getMessage(), ErrorType.INTERNAL_ERROR, ai.getCode());
        }
        if (ex instanceof GraphQlUserInputException) {
            return error(env, ex.getMessage(), ErrorType.BAD_REQUEST, "BAD_USER_INPUT");
        }
        if (ex instanceof GraphQlUpstreamException up) {
            Throwable cause = up.getCause();
            log.error("graphql upstream_error operation={} error={}", up.getOperation(),
                    cause == null ? "?" : cause.getClass().getSimpleName() + ": " + cause.getMessage());
            return error(env, up.getOperation() + " is unavailable right now", ErrorType.INTERNAL_ERROR, "UPSTREAM_ERROR");
        }
        return null;
    }

    private static GraphQLError error(DataFetchingEnvironment env, String message, ErrorType type, String code) {
        return GraphqlErrorBuilder.newError(env)
                .message(message)
                .errorType(type)
                .extensions(Map.of("code", code))
                .build();
    }
}
