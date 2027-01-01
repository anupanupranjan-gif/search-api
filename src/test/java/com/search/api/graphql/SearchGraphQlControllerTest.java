// Copyright (c) 2026 Anup Ranjan. Licensed under Apache 2.0 (https://www.apache.org/licenses/LICENSE-2.0)
package com.search.api.graphql;

import com.search.api.model.SearchRequest;
import com.search.api.model.SearchResponse;
import com.search.api.model.SearchResponse.SearchHit;
import com.search.api.service.SearchService;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.graphql.test.autoconfigure.GraphQlTest;
import org.springframework.context.annotation.Import;
import org.springframework.graphql.test.tester.GraphQlTester;
import org.springframework.test.context.bean.override.mockito.MockitoBean;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * NR-235: the GraphQL slice only — schema + controller + error resolver, SearchService mocked.
 * The Node equivalent is test/search.test.ts calling yoga.fetch() against a fake search-api.
 */
@GraphQlTest(SearchGraphQlController.class)
@Import(GraphQlErrorResolver.class)
class SearchGraphQlControllerTest {

    @Autowired
    GraphQlTester graphQlTester;

    @MockitoBean
    SearchService searchService;

    private static SearchHit hit(String id, String title, String category) {
        SearchHit h = new SearchHit();
        h.setProductId(id);
        h.setTitle(title);
        h.setBrand("Columbia");
        h.setPrice(89.99);
        h.setRating(4.5);
        h.setCategory(category);
        h.setProductVector(List.of(0.1f, 0.2f));
        h.setDescription("long text the listing never shows");
        return h;
    }

    private static SearchResponse response(long total, SearchHit... hits) {
        // (total, page, size, mode, tookMs, hits)
        return new SearchResponse(total, 0, hits.length, "hybrid", 5, List.of(hits));
    }

    @Test
    void searchReturnsTheSchemaShape() throws Exception {
        when(searchService.search(any())).thenReturn(response(2938,
                hit("B01", "Rain Jacket", "{\"element\": \"Sports & Outdoors\"}"),
                hit("B02", "Snow Boots", "AMAZON FASHION")));

        graphQlTester.document("{ search(query: \"rain jacket\", first: 2) { total products { id title brand price rating category } } }")
                .execute()
                .errors().verify()
                .path("search.total").entity(Integer.class).isEqualTo(2938)
                .path("search.products[0]").entity(Map.class).isEqualTo(Map.of(
                        "id", "B01", "title", "Rain Jacket", "brand", "Columbia",
                        "price", 89.99, "rating", 4.5, "category", "Sports & Outdoors"))
                .path("search.products[1].category").entity(String.class).isEqualTo("AMAZON FASHION");
    }

    @Test
    void passesTheArgumentsToSearchService() throws Exception {
        when(searchService.search(any())).thenReturn(response(0));

        graphQlTester.document("{ search(query: \"  boots  \", first: 20) { total } }").execute().errors().verify();

        ArgumentCaptor<SearchRequest> req = ArgumentCaptor.forClass(SearchRequest.class);
        verify(searchService).search(req.capture());
        assertThat(req.getValue().getQuery()).isEqualTo("boots");
        assertThat(req.getValue().getSize()).isEqualTo(20);
        assertThat(req.getValue().getMode()).isEqualTo("hybrid");
        assertThat(req.getValue().getPage()).isZero();
    }

    @Test
    void firstDefaultsToTenFromTheSchema() throws Exception {
        when(searchService.search(any())).thenReturn(response(0));
        graphQlTester.document("{ search(query: \"boots\") { total } }").execute().errors().verify();
        ArgumentCaptor<SearchRequest> req = ArgumentCaptor.forClass(SearchRequest.class);
        verify(searchService).search(req.capture());
        assertThat(req.getValue().getSize()).isEqualTo(10);
    }

    @Test
    void fieldsNotInTheSchemaCannotBeAsked() throws Exception {
        graphQlTester.document("{ search(query: \"boots\") { products { productVector } } }")
                .execute()
                .errors().expect(e -> e.getMessage().contains("productVector")).verify();
        verify(searchService, never()).search(any());
    }

    @Test
    void badArgumentsAreUserErrorsAndNeverSearch() throws Exception {
        for (String doc : List.of(
                "{ search(query: \"   \") { total } }",
                "{ search(query: \"" + "x".repeat(201) + "\") { total } }",
                "{ search(query: \"boots\", first: 0) { total } }",
                "{ search(query: \"boots\", first: 51) { total } }")) {
            graphQlTester.document(doc).execute()
                    .errors().expect(e -> "BAD_USER_INPUT".equals(e.getExtensions().get("code"))).verify()
                    .path("search").pathDoesNotExist(); // SearchResult! is non-null → the null bubbles up: data = null
        }
        verify(searchService, never()).search(any());
    }

    @Test
    void searchFailureIsAnUpstreamErrorWithoutInternals() throws Exception {
        when(searchService.search(any())).thenThrow(new RuntimeException("es-http://10.0.0.5:9200 connection refused"));

        graphQlTester.document("{ search(query: \"boots\") { total } }").execute()
                .errors().expect(e -> "UPSTREAM_ERROR".equals(e.getExtensions().get("code"))
                        && e.getMessage().equals("search is unavailable right now")).verify()
                .path("search").pathDoesNotExist(); // SearchResult! is non-null → the null bubbles up: data = null
    }

    @Test
    void priceLabelIsComputedFromPrice() throws Exception {
        SearchHit noPrice = hit("B02", "Snow Boots", "AMAZON FASHION");
        noPrice.setPrice(null);
        SearchHit expensive = hit("B03", "Tent", "Sports & Outdoors");
        expensive.setPrice(1299.0);
        when(searchService.search(any())).thenReturn(response(3,
                hit("B01", "Rain Jacket", "Sports & Outdoors"), noPrice, expensive));

        graphQlTester.document("{ search(query: \"boots\") { products { priceLabel } } }")
                .execute()
                .path("search.products[*].priceLabel")
                .entityList(String.class)
                .containsExactly("$89.99", "Price N/A", "$1,299.00");
    }

    @Test
    void priceLabelRules() {
        assertThat(PriceLabels.of(89.99)).isEqualTo("$89.99");
        assertThat(PriceLabels.of(5.0)).isEqualTo("$5.00");
        assertThat(PriceLabels.of(0.0)).isEqualTo("Price N/A");
        assertThat(PriceLabels.of(null)).isEqualTo("Price N/A");
        assertThat(PriceLabels.of(Double.NaN)).isEqualTo("Price N/A");
    }

    @Test
    void categoryCleaning() {
        assertThat(CategoryValues.clean("{\"element\": \" Toys & Games \"}")).isEqualTo("Toys & Games");
        assertThat(CategoryValues.clean("{\"element\": \"\"}")).isNull();
        assertThat(CategoryValues.clean("  ")).isNull();
        assertThat(CategoryValues.clean(null)).isNull();
        assertThat(CategoryValues.clean("{not json")).isEqualTo("{not json");
        assertThat(CategoryValues.clean("Automotive")).isEqualTo("Automotive");
    }
}
