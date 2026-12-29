// Copyright (c) 2026 Anup Ranjan. Licensed under Apache 2.0 (https://www.apache.org/licenses/LICENSE-2.0)
package com.search.api.service;

import co.elastic.clients.elasticsearch._types.SortOptions;
import com.search.api.model.SearchResponse.SearchHit;
import com.search.api.model.SortOrder;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/** NR-247: sort parameter parsing, in-memory sort of the relevant set, and the ES sort for q=*. */
class ResultSorterTest {

    private static SearchHit hit(String id, Double price, Double rating) {
        SearchHit h = new SearchHit();
        h.setProductId(id);
        h.setPrice(price);
        h.setRating(rating);
        return h;
    }

    private static List<String> ids(List<SearchHit> hits) {
        return hits.stream().map(SearchHit::getProductId).toList();
    }

    // relevance order: A, B, C, D, E
    private static final List<SearchHit> RELEVANT = List.of(
            hit("A", 30.0, 4.0),
            hit("B", null, 5.0),
            hit("C", 10.0, null),
            hit("D", 30.0, 3.0),
            hit("E", 0.0, 4.5));

    @Test
    void parsesSortParameter() {
        assertEquals(SortOrder.RELEVANT, SortOrder.parse(null));
        assertEquals(SortOrder.RELEVANT, SortOrder.parse(" "));
        assertEquals(SortOrder.PRICE_ASC, SortOrder.parse("price_asc"));
        assertEquals(SortOrder.PRICE_DESC, SortOrder.parse(" PRICE_DESC "));
        assertEquals(SortOrder.RATING, SortOrder.parse("rating"));
        assertEquals(SortOrder.RECOMMENDED, SortOrder.parse("recommended"));
    }

    @Test
    void rejectsUnknownSortAndExplainsBestseller() {
        IllegalArgumentException bad = assertThrows(IllegalArgumentException.class, () -> SortOrder.parse("cheapest"));
        assertTrue(bad.getMessage().contains("relevant, price_asc, price_desc, rating, recommended"), bad.getMessage());
        assertFalse(bad.getMessage().contains("cheapest"), "input is not echoed back");
        IllegalArgumentException best = assertThrows(IllegalArgumentException.class, () -> SortOrder.parse("bestseller"));
        assertTrue(best.getMessage().contains("no rating counts"), best.getMessage());
    }

    @Test
    void relevantKeepsOrderAndReturnsACopy() {
        List<SearchHit> out = ResultSorter.sort(RELEVANT, SortOrder.RELEVANT);
        assertEquals(List.of("A", "B", "C", "D", "E"), ids(out));
        assertNotSame(RELEVANT, out);
    }

    @Test
    void priceAscendingPutsMissingLastAndKeepsRelevanceOnTies() {
        // E is free (0.0 is a real price), A and D tie at 30 -> A first (more relevant), B has no price
        assertEquals(List.of("E", "C", "A", "D", "B"), ids(ResultSorter.sort(RELEVANT, SortOrder.PRICE_ASC)));
    }

    @Test
    void priceDescendingAlsoPutsMissingLast() {
        assertEquals(List.of("A", "D", "C", "E", "B"), ids(ResultSorter.sort(RELEVANT, SortOrder.PRICE_DESC)));
    }

    @Test
    void ratingDescendingMissingLast() {
        assertEquals(List.of("B", "E", "A", "D", "C"), ids(ResultSorter.sort(RELEVANT, SortOrder.RATING)));
    }

    @Test
    void recommendedBlendsRankAndRating() {
        // relevance by rank: A 1.0, B .75, C .5, D .25, E 0
        // blended: A .6+.32=.92  B .45+.4=.85  C .3+0=.30  D .15+.24=.39  E 0+.36=.36
        assertEquals(List.of("A", "B", "D", "E", "C"), ids(ResultSorter.sort(RELEVANT, SortOrder.RECOMMENDED)));
        assertEquals(List.of("X"), ids(ResultSorter.sort(List.of(hit("X", 1.0, 1.0)), SortOrder.RECOMMENDED)));
        assertEquals(List.of(), ids(ResultSorter.sort(List.of(), SortOrder.RECOMMENDED)));
    }

    @Test
    void esSortForCategoryBrowsing() {
        assertEquals(List.of(), ResultSorter.esSort(SortOrder.RELEVANT));
        assertEquals("[{\"price\":{\"missing\":\"_last\",\"order\":\"asc\"}},{\"product_id.keyword\":{\"order\":\"asc\"}}]",
                json(ResultSorter.esSort(SortOrder.PRICE_ASC)));
        assertEquals("[{\"price\":{\"missing\":\"_last\",\"order\":\"desc\"}},{\"product_id.keyword\":{\"order\":\"asc\"}}]",
                json(ResultSorter.esSort(SortOrder.PRICE_DESC)));
        assertEquals(json(ResultSorter.esSort(SortOrder.RATING)), json(ResultSorter.esSort(SortOrder.RECOMMENDED)));
        assertTrue(json(ResultSorter.esSort(SortOrder.RATING)).startsWith("[{\"rating\":{\"missing\":\"_last\",\"order\":\"desc\"}}"));
    }

    private static String json(List<SortOptions> sort) {
        // The client's toString() is "SortOptions: {json}"; keep the JSON part.
        return "[" + String.join(",", sort.stream().map(s -> s.toString().substring(s.toString().indexOf('{'))).toList()) + "]";
    }
}
