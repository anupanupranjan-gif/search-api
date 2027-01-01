// Copyright (c) 2026 Anup Ranjan. Licensed under Apache 2.0 (https://www.apache.org/licenses/LICENSE-2.0)
package com.search.api.graphql;

import com.search.api.model.SearchResponse.SearchHit;
import com.search.api.service.SearchService;
import org.springframework.context.annotation.Configuration;
import org.springframework.graphql.execution.BatchLoaderRegistry;
import reactor.core.publisher.Mono;

import java.util.ArrayList;
import java.util.Map;
import java.util.function.Function;
import java.util.stream.Collectors;

/**
 * NR-237 step 2: one DataLoader per request for product lookups (Node: {@code new DataLoader(batchFn)} in
 * loaders.ts, created per request in the Yoga context).
 *
 * <p>Every {@code loader.load(id)} during one request is collected; when graphql-java has no more work
 * that doesn't depend on those values, the loader calls this function ONCE with all the distinct IDs →
 * one Elasticsearch multi-get. Spring creates a fresh DataLoader per request, so nothing is cached
 * across shoppers.
 *
 * <p>Why not {@code @BatchMapping}? It's the same machinery, but keyed by the PARENT object: it batches a
 * child field across a list of parents (e.g. {@code Product.brandInfo} for 20 products). Our N+1 is at the
 * root ({@code product(id)} repeated under aliases), which has no parent list — so the loader is
 * registered here and injected into the {@code @QueryMapping} methods instead.
 */
@Configuration
public class ProductBatchLoader {

    public ProductBatchLoader(BatchLoaderRegistry registry, SearchService searchService) {
        // Mapped: returns id -> product; IDs missing from the index simply aren't in the map → null.
        registry.forTypePair(String.class, SearchHit.class)
                .registerMappedBatchLoader((ids, env) -> Mono.fromCallable(() -> {
                    Map<String, SearchHit> found = searchService.getByIds(new ArrayList<>(ids)).stream()
                            .collect(Collectors.toMap(SearchHit::getProductId, Function.identity(), (a, b) -> a));
                    return found;
                }));
    }
}
