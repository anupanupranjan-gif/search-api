// Copyright (c) 2026 Anup Ranjan. Licensed under Apache 2.0 (https://www.apache.org/licenses/LICENSE-2.0)
package com.search.api.graphql;

import graphql.ErrorType;
import graphql.GraphqlErrorBuilder;
import graphql.analysis.FieldComplexityCalculator;
import graphql.analysis.MaxQueryComplexityInstrumentation;
import graphql.analysis.MaxQueryDepthInstrumentation;
import graphql.execution.AbortExecutionException;
import graphql.execution.instrumentation.Instrumentation;
import graphql.execution.instrumentation.InstrumentationContext;
import graphql.execution.instrumentation.InstrumentationState;
import graphql.execution.instrumentation.SimplePerformantInstrumentation;
import graphql.execution.instrumentation.parameters.InstrumentationValidationParameters;
import graphql.language.Document;
import graphql.language.Field;
import graphql.language.FragmentDefinition;
import graphql.language.FragmentSpread;
import graphql.language.InlineFragment;
import graphql.language.OperationDefinition;
import graphql.language.Selection;
import graphql.language.SelectionSet;
import graphql.validation.ValidationError;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * NR-237 (mirror of the BFF's queryLimits.ts): refuse a too-big query before any data fetcher runs.
 * Same numbers and code ({@code QUERY_TOO_COMPLEX}) as the BFF.
 *
 * <p>Spring Boot picks up every {@link Instrumentation} bean and chains them into the GraphQL engine.
 * graphql-java ships depth and complexity instrumentations; an alias limit it doesn't have, so that one
 * is ours. Page size ({@code first} ≤ 50, {@code ids} ≤ 50) is checked in the controller.
 */
@Configuration
public class GraphQlLimits {

    public static final int MAX_DEPTH = 8;
    public static final int MAX_ALIASES = 15;
    public static final int MAX_COST = 100;

    /** Upstream work per field; unlisted fields cost 0 (they read data already fetched). */
    static final Map<String, Integer> FIELD_COST = Map.of(
            "search", 10,   // one search (+ NexaRank enrich, LLM stages) — seconds when uncached
            "askAi", 50,    // one LLM answer — the most expensive thing a client can trigger
            "product", 1);  // batched by the DataLoader, but still work for Elasticsearch

    /** Depth: our schema has no cycles (deepest real query is 4); this guards future ones. */
    @Bean
    public Instrumentation maxDepth() {
        return new MaxQueryDepthInstrumentation(MAX_DEPTH, info -> {
            throw tooComplex("query depth " + info.getDepth() + " exceeds the limit of " + MAX_DEPTH);
        });
    }

    /**
     * Cost. Runs at the start of execution, AFTER variables are known — so {@code products(ids: $ids)}
     * is priced with the real list. (The BFF's validation rule had to re-check variable lists in a
     * second pass for exactly this reason: the NR-232 exercise.)
     */
    @Bean
    public Instrumentation maxCost() {
        return new MaxQueryComplexityInstrumentation(MAX_COST, costCalculator(), info -> {
            throw tooComplex("query cost " + info.getComplexity() + " exceeds the limit of " + MAX_COST);
        });
    }

    static FieldComplexityCalculator costCalculator() {
        return (env, childCost) -> {
            String name = env.getField().getName();
            if (name.equals("products") && env.getArguments().get("ids") instanceof List<?> ids) {
                return Math.max(1, ids.size()) + childCost; // 1 per ID
            }
            return FIELD_COST.getOrDefault(name, 0) + childCost;
        };
    }

    /** Aliases: each alias of {@code search} is another search — count them across the whole document. */
    @Bean
    public Instrumentation maxAliases() {
        return new SimplePerformantInstrumentation() {
            @Override
            public InstrumentationContext<List<ValidationError>> beginValidation(
                    InstrumentationValidationParameters parameters, InstrumentationState state) {
                int aliases = countAliases(parameters.getDocument());
                if (aliases > MAX_ALIASES) {
                    throw tooComplex("query uses " + aliases + " aliases, the limit is " + MAX_ALIASES);
                }
                return super.beginValidation(parameters, state);
            }
        };
    }

    static int countAliases(Document doc) {
        Map<String, FragmentDefinition> fragments = new java.util.HashMap<>();
        doc.getDefinitionsOfType(FragmentDefinition.class).forEach(f -> fragments.put(f.getName(), f));
        int total = 0;
        for (OperationDefinition op : doc.getDefinitionsOfType(OperationDefinition.class)) {
            total += count(op.getSelectionSet(), fragments, new HashSet<>());
        }
        return total;
    }

    private static int count(SelectionSet set, Map<String, FragmentDefinition> fragments, Set<String> seen) {
        if (set == null) return 0;
        int n = 0;
        for (Selection<?> sel : set.getSelections()) {
            if (sel instanceof Field f) {
                if (f.getAlias() != null) n++;
                n += count(f.getSelectionSet(), fragments, seen);
            } else if (sel instanceof InlineFragment inl) {
                n += count(inl.getSelectionSet(), fragments, seen);
            } else if (sel instanceof FragmentSpread spread) {
                FragmentDefinition def = fragments.get(spread.getName());
                if (def != null && seen.add(spread.getName())) { // unknown/cyclic: validation reports it
                    n += count(def.getSelectionSet(), fragments, seen);
                    seen.remove(spread.getName());
                }
            }
        }
        return n;
    }

    static AbortExecutionException tooComplex(String message) {
        return new AbortExecutionException(List.of(GraphqlErrorBuilder.newError()
                .message(message)
                .errorType(ErrorType.ValidationError)
                .extensions(Map.of("code", "QUERY_TOO_COMPLEX"))
                .build()));
    }
}
