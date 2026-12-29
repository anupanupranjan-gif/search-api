package com.search.api.model;

public class SearchRequest {

    private String query;
    private String mode = "hybrid"; // hybrid | vector | keyword
    private String category;
    private String brand;
    private Double minPrice;
    private Double maxPrice;
    private int page = 0;
    private int size = 20;

    public String getQuery() { return query; }
    public void setQuery(String query) { this.query = query; }

    public String getMode() { return mode; }
    public void setMode(String mode) { this.mode = mode; }

    public String getCategory() { return category; }
    public void setCategory(String category) { this.category = category; }

    public String getBrand() { return brand; }
    public void setBrand(String brand) { this.brand = brand; }

    public Double getMinPrice() { return minPrice; }
    public void setMinPrice(Double minPrice) { this.minPrice = minPrice; }

    public Double getMaxPrice() { return maxPrice; }
    public void setMaxPrice(Double maxPrice) { this.maxPrice = maxPrice; }

    public int getPage() { return page; }
    public void setPage(int page) { this.page = page; }

    public int getSize() { return size; }
    public void setSize(int size) { this.size = size; }

    private java.util.Map<String, String> selectedFacets;
    private String sessionId;

    public java.util.Map<String, String> getSelectedFacets() { return selectedFacets; }
    public void setSelectedFacets(java.util.Map<String, String> selectedFacets) {
        this.selectedFacets = selectedFacets;
    }
    public String getSessionId() { return sessionId; }
    public void setSessionId(String sessionId) { this.sessionId = sessionId; }

    // NR-209: rating floor (explicit, or extracted from "4 stars and up"), and
    // whether NexaRank's query-extracted filters may be applied at all — false
    // when the shopper removed an auto-applied filter chip in the UI.
    private Double minRating;
    private boolean autoFilters = true;

    public Double getMinRating() { return minRating; }
    public void setMinRating(Double minRating) { this.minRating = minRating; }
    public boolean isAutoFilters() { return autoFilters; }
    public void setAutoFilters(boolean autoFilters) { this.autoFilters = autoFilters; }

    // NR-247: result order (default relevance).
    private SortOrder sort = SortOrder.RELEVANT;

    public SortOrder getSort() { return sort; }
    public void setSort(SortOrder sort) { this.sort = sort == null ? SortOrder.RELEVANT : sort; }

    /** Shallow copy, used to re-run a search without auto-applied filters. */
    public SearchRequest copy() {
        SearchRequest c = new SearchRequest();
        c.query = query; c.mode = mode; c.category = category; c.brand = brand;
        c.minPrice = minPrice; c.maxPrice = maxPrice; c.page = page; c.size = size;
        c.selectedFacets = selectedFacets; c.sessionId = sessionId;
        c.minRating = minRating; c.autoFilters = autoFilters; c.sort = sort;
        return c;
    }
}
