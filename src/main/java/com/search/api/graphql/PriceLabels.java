// Copyright (c) 2026 Anup Ranjan. Licensed under Apache 2.0 (https://www.apache.org/licenses/LICENSE-2.0)
package com.search.api.graphql;

import java.util.Locale;

/** Display text for a price, shared by the GraphQL field and its tests. */
final class PriceLabels {

    static final String MISSING = "Price N/A";

    private PriceLabels() {}

    /** {@code 89.99 -> "$89.99"}, {@code 1299 -> "$1,299.00"}; null, 0, negative or NaN -> "Price N/A". */
    static String of(Double price) {
        if (price == null || price.isNaN() || price <= 0) return MISSING;
        return String.format(Locale.US, "$%,.2f", price);
    }
}
