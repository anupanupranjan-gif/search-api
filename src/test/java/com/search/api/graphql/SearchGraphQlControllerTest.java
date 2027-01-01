// Copyright (c) 2026 Anup Ranjan. Licensed under Apache 2.0 (https://www.apache.org/licenses/LICENSE-2.0)
package com.search.api.graphql;

import com.search.api.model.SearchRequest;
import com.search.api.model.SearchResponse;
import com.search.api.model.SearchResponse.SearchHit;
import com.search.api.service.AskAnswerService;
import com.search.api.service.SearchService;
import com.search.api.model.SearchRequest;
import org.mockito.ArgumentCaptor;
import java.util.LinkedHashMap;
import java.util.Map;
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
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * NR-235: the GraphQL slice only — schema + controller + error resolver, SearchService mocked.
 * The Node equivalent is test/search.test.ts calling yoga.fetch() against a fake search-api.
 */
@GraphQlTest(controllers = SearchGraphQlController.class, properties = "graphql.ask-timeout-ms=300")
@Import({GraphQlErrorResolver.class, ProductBatchLoader.class, GraphQlLimits.class})
class SearchGraphQlControllerTest {

    @Autowired
    GraphQlTester graphQlTester;

    @MockitoBean
    SearchService searchService;

    @MockitoBean
    AskAnswerService askAnswerService;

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
    void firstDefaultsToTwentyFromTheSchema() throws Exception {
        when(searchService.search(any())).thenReturn(response(0));
        graphQlTester.document("{ search(query: \"boots\") { total } }").execute().errors().verify();
        ArgumentCaptor<SearchRequest> req = ArgumentCaptor.forClass(SearchRequest.class);
        verify(searchService).search(req.capture());
        assertThat(req.getValue().getSize()).isEqualTo(20);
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

    // ---------- NR-236: filters, facets, askAi ----------

    private static Map<String, Object> rawFacets() {
        Map<String, Object> facets = new LinkedHashMap<>();
        facets.put("brand.keyword", Map.of("fieldName", "brand.keyword", "displayLabel", "Brand", "facetType", "TERMS",
                "buckets", List.of(Map.of("value", "Columbia", "count", 12),
                        Map.of("value", "{\"element\": \"Sports & Outdoors\"}", "count", 3),
                        Map.of("value", "NoCount"))));          // hidden count -> skipped
        facets.put("price", Map.of("fieldName", "price", "displayLabel", "Price", "facetType", "RANGE",
                "buckets", List.of(Map.of("from", 0.0, "to", 50.0, "count", 7), Map.of("from", 50.0, "to", 100.0))));
        facets.put("in_stock", Map.of("fieldName", "in_stock", "facetType", "BOOLEAN", "buckets", List.of()));
        return facets;
    }

    private SearchResponse withFacets(SearchHit... hits) {
        SearchResponse r = response(hits.length, hits);
        r.setFacets(rawFacets());
        return r;
    }

    @Test
    void filtersReachSearchService() throws Exception {
        when(searchService.search(any())).thenReturn(response(0));
        graphQlTester.document("{ search(query: \"boots\", filters: {brand: \" Columbia \", category: \"\", minPrice: 10, maxPrice: 100, minRating: 4}) { total } }")
                .execute().errors().verify();
        ArgumentCaptor<SearchRequest> req = ArgumentCaptor.forClass(SearchRequest.class);
        verify(searchService).search(req.capture());
        assertThat(req.getValue().getBrand()).isEqualTo("Columbia");
        assertThat(req.getValue().getCategory()).isNull();
        assertThat(req.getValue().getMinPrice()).isEqualTo(10.0);
        assertThat(req.getValue().getMaxPrice()).isEqualTo(100.0);
        assertThat(req.getValue().getMinRating()).isEqualTo(4.0);
    }

    @Test
    void badFiltersAreUserErrorsAndNeverSearch() throws Exception {
        for (String f : List.of("{minPrice: -1}", "{minPrice: 50, maxPrice: 10}", "{minRating: 6}", "{minRating: 0}")) {
            graphQlTester.document("{ search(query: \"boots\", filters: " + f + ") { total } }").execute()
                    .errors().satisfy(errs -> assertThat(errs.getFirst().getExtensions()).containsEntry("code", "BAD_USER_INPUT"));
        }
        verify(searchService, never()).search(any());
    }

    @Test
    void explicitNullFirstMeansTwenty() throws Exception {
        when(searchService.search(any())).thenReturn(response(0));
        graphQlTester.document("{ search(query: \"boots\", first: null) { total } }").execute().errors().verify();
        ArgumentCaptor<SearchRequest> req = ArgumentCaptor.forClass(SearchRequest.class);
        verify(searchService).search(req.capture());
        assertThat(req.getValue().getSize()).isEqualTo(20);
    }

    @Test
    void facetsAreTypedWithInlineFragments() throws Exception {
        when(searchService.search(any())).thenReturn(withFacets(hit("B01", "Rain Jacket", "X")));
        var res = graphQlTester.document("""
                { search(query: "boots") { facets { __typename field label
                    ... on TermsFacet { values { value label count } }
                    ... on RangeFacet { ranges { from to count } } } } }""").execute();
        res.path("search.facets[*].__typename").entityList(String.class).containsExactly("TermsFacet", "RangeFacet");
        res.path("search.facets[0].field").entity(String.class).isEqualTo("brand");
        res.path("search.facets[0].values[*].label").entityList(String.class).containsExactly("Columbia", "Sports & Outdoors");
        res.path("search.facets[0].values[1].value").entity(String.class).isEqualTo("{\"element\": \"Sports & Outdoors\"}");
        res.path("search.facets[1].ranges[1].count").valueIsNull();
        res.path("search.facets[1].ranges[0].count").entity(Integer.class).isEqualTo(7);
    }

    @Test
    void askAiDoesNotRunUnlessSelected() throws Exception {
        when(searchService.search(any())).thenReturn(response(1, hit("B01", "Rain Jacket", "X")));
        graphQlTester.document("{ search(query: \"boots\") { products { id } } }").execute().errors().verify();
        verify(askAnswerService, never()).answer(anyString(), anyList(), anyBoolean());
    }

    @Test
    void askAiUsesThePageProductsWithoutASecondSearch() throws Exception {
        when(searchService.search(any())).thenReturn(response(2, hit("B01", "Rain Jacket", "X"), hit("B02", "Boots", "X")));
        when(askAnswerService.answer(eq("waterproof boots"), eq(List.of("B01", "B02")), eq(false)))
                .thenReturn(new AskAnswerService.Result("waterproof boots", "B02 is waterproof.", true, false, "answer", List.of("B01", "B02")));
        var res = graphQlTester.document("{ search(query: \"waterproof boots\") { askAi { text productIds cached } } }").execute();
        res.errors().verify();
        res.path("search.askAi.text").entity(String.class).isEqualTo("B02 is waterproof.");
        res.path("search.askAi.productIds").entityList(String.class).containsExactly("B01", "B02");
        verify(searchService).search(any()); // exactly one search
    }

    @Test
    void askAiFailureIsAPartialResult() throws Exception {
        when(searchService.search(any())).thenReturn(withFacets(hit("B01", "Rain Jacket", "X"), hit("B02", "Boots", "X")));
        when(askAnswerService.answer(anyString(), anyList(), anyBoolean()))
                .thenReturn(new AskAnswerService.Result("q", "Could not generate an answer", false, false, "answer", List.of()));
        var res = graphQlTester.document("{ search(query: \"boots\") { products { id } facets { field } askAi { text } } }").execute();
        res.errors().satisfy(errs -> {
            assertThat(errs).hasSize(1);
            assertThat(errs.getFirst().getExtensions()).containsEntry("code", "AI_UNAVAILABLE");
            assertThat(errs.getFirst().getPath()).isEqualTo("search.askAi");
        });
        res.path("search.products[*].id").entityList(String.class).containsExactly("B01", "B02");
        res.path("search.facets").entityList(Object.class).hasSize(2);
        res.path("search.askAi").valueIsNull();
    }

    @Test
    void askAiExceptionAndTimeout() throws Exception {
        when(searchService.search(any())).thenReturn(response(2, hit("B01", "A", "X"), hit("B02", "B", "X")));
        when(askAnswerService.answer(anyString(), anyList(), anyBoolean())).thenThrow(new RuntimeException("ollama down at 10.0.0.9"));
        graphQlTester.document("{ search(query: \"boots\") { askAi { text } } }").execute()
                .errors().satisfy(errs -> {
                    assertThat(errs.getFirst().getExtensions()).containsEntry("code", "AI_UNAVAILABLE");
                    assertThat(errs.getFirst().getMessage()).doesNotContain("10.0.0.9");
                });

        doAnswer(inv -> {
            Thread.sleep(2000); // longer than graphql.ask-timeout-ms=300
            return new AskAnswerService.Result("q", "late", true, false, "answer", List.of());
        }).when(askAnswerService).answer(anyString(), anyList(), anyBoolean());
        graphQlTester.document("{ search(query: \"boots\") { products { id } askAi { text } } }").execute()
                .errors().satisfy(errs -> assertThat(errs.getFirst().getExtensions()).containsEntry("code", "AI_TIMEOUT"));
    }

    @Test
    void askAiInputRules() throws Exception {
        when(searchService.search(any())).thenReturn(response(1, hit("B01", "A", "X")));
        graphQlTester.document("{ search(query: \"boots\") { askAi(question: \"hi\") { text } } }").execute()
                .errors().satisfy(errs -> assertThat(errs.getFirst().getExtensions()).containsEntry("code", "BAD_USER_INPUT"));
        graphQlTester.document("{ search(query: \"boots\") { askAi(compare: true) { text } } }").execute()
                .errors().satisfy(errs -> assertThat(errs.getFirst().getMessage()).contains("at least 2"));
        verify(askAnswerService, never()).answer(anyString(), anyList(), anyBoolean());
    }

    // ---------- NR-237: product lookups (N+1) ----------

    private void stubLookups() throws Exception {
        when(searchService.getByIds(anyList())).thenAnswer(inv -> {
            List<String> ids = inv.getArgument(0);
            return ids.stream().filter(id -> !id.equals("B0MISSING")).map(id -> hit(id, "P " + id, "X")).toList();
        });
    }

    static final String CART = """
            { a: product(id: "B01") { id title } b: product(id: "B02") { id } c: product(id: "B0MISSING") { id }
              d: product(id: "B03") { id } list: products(ids: ["B04", "B01", "B0MISSING"]) { id } }""";

    @Test
    void cartPageLookups() throws Exception {
        stubLookups();
        var res = graphQlTester.document(CART).execute();
        res.errors().verify();
        res.path("a.title").entity(String.class).isEqualTo("P B01");
        res.path("c").valueIsNull();
        res.path("list[0].id").entity(String.class).isEqualTo("B04");
        res.path("list[2]").valueIsNull();
        // Step 1 (naive) made 7 calls here; the DataLoader makes one, with the distinct IDs.
        ArgumentCaptor<List<String>> ids = ArgumentCaptor.captor();
        verify(searchService, org.mockito.Mockito.times(1)).getByIds(ids.capture());
        assertThat(ids.getValue()).containsExactlyInAnyOrder("B01", "B02", "B0MISSING", "B03", "B04");
    }

    @Test
    void badIdsAreUserErrors() throws Exception {
        graphQlTester.document("{ product(id: \"../etc\") { id } }").execute()
                .errors().satisfy(errs -> assertThat(errs.getFirst().getExtensions()).containsEntry("code", "BAD_USER_INPUT"));
        graphQlTester.document("{ products(ids: []) { id } }").execute()
                .errors().satisfy(errs -> assertThat(errs.getFirst().getExtensions()).containsEntry("code", "BAD_USER_INPUT"));
        verify(searchService, never()).getByIds(anyList());
    }

    // ---------- NR-237: query limits ----------

    private void assertTooComplex(String doc, Map<String, Object> vars, String messagePart) {
        var req = graphQlTester.document(doc);
        if (vars != null) vars.forEach(req::variable);
        req.execute().errors().satisfy(errs -> {
            assertThat(errs).hasSize(1);
            assertThat(errs.getFirst().getExtensions()).containsEntry("code", "QUERY_TOO_COMPLEX");
            assertThat(errs.getFirst().getMessage()).contains(messagePart);
        });
    }

    @Test
    void tooManyAliasesIsRefusedBeforeAnySearch() throws Exception {
        StringBuilder doc = new StringBuilder("{");
        for (int i = 0; i < 16; i++) doc.append(" p").append(i).append(": product(id: \"B0").append(i).append("\") { id }");
        assertTooComplex(doc.append(" }").toString(), null, "16 aliases");
        verify(searchService, never()).getByIds(anyList());
    }

    @Test
    void costCountsSearchesAskAiAndIds() throws Exception {
        // 3 searches with askAi = 3 × (10 + 50) = 180 > 100
        assertTooComplex("{ a: search(query: \"boots\") { askAi { text } } b: search(query: \"hats\") { askAi { text } } c: search(query: \"tents\") { total } }",
                null, "cost");
        verify(searchService, never()).search(any());
        // products(ids: $ids) priced with the real variable value: 50 ids + 6 searches (60) = 110
        List<String> ids = java.util.stream.IntStream.range(0, 50).mapToObj(i -> "B0" + (1000 + i)).toList();
        assertTooComplex("query Cart($ids: [ID!]!) { products(ids: $ids) { id } s1: search(query: \"a1\") { total } s2: search(query: \"a2\") { total } s3: search(query: \"a3\") { total } s4: search(query: \"a4\") { total } s5: search(query: \"a5\") { total } s6: search(query: \"a6\") { total } }",
                Map.of("ids", ids), "110");
        verify(searchService, never()).getByIds(anyList());
    }

    @Test
    void normalPagesAreUnderTheLimits() throws Exception {
        stubLookups();
        when(searchService.search(any())).thenReturn(withFacets(hit("B01", "A", "X"), hit("B02", "B", "X")));
        when(askAnswerService.answer(anyString(), anyList(), anyBoolean()))
                .thenReturn(new AskAnswerService.Result("q", "ok", true, false, "answer", List.of("B01")));
        graphQlTester.document("{ search(query: \"boots\") { total products { id priceLabel } facets { field } askAi { text } } }")
                .execute().errors().verify();                   // 10 + 50 = 60
        graphQlTester.document(CART).execute().errors().verify(); // 4 + 3 = 7, 5 aliases
    }

    @Test
    void costCalculatorAndAliasCounter() {
        var doc = new graphql.parser.Parser().parseDocument(
                "query { a: product(id: \"1\") { ...F } } fragment F on Product { t: title }");
        assertThat(GraphQlLimits.countAliases(doc)).isEqualTo(2);
    }

    @Test
    void introspectionIsOffByDefault() {
        graphQlTester.document("{ __schema { types { name } } }").execute()
                .errors().satisfy(errs -> assertThat(errs).isNotEmpty());
    }
}
