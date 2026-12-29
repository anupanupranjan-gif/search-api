// Copyright (c) 2026 Anup Ranjan. Licensed under Apache 2.0 (https://www.apache.org/licenses/LICENSE-2.0)
package com.search.api.service;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

/** NR-247: the search cache key must differ per sort order. */
class SearchCacheKeyTest {

    @Test
    void sortIsPartOfTheKey() {
        CacheService cache = new CacheService(null);
        String relevant = cache.searchKey("boots", "hybrid", null, null, null, null, null, true, 0, "f", "1", "relevant");
        String price = cache.searchKey("boots", "hybrid", null, null, null, null, null, true, 0, "f", "1", "price_asc");
        assertNotEquals(relevant, price);
        assertEquals(relevant, cache.searchKey("boots", "hybrid", null, null, null, null, null, true, 0, "f", "1", null),
                "null sort = relevant");
    }
}
