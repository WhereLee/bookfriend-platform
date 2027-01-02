package com.bookfriend.gateway.config;

import java.util.ArrayList;
import java.util.List;

public class Cors {
    /** Exact origins allowed to call the API cross-origin (no wildcard); empty = same-origin only. */
    private List<String> allowedOrigins = new ArrayList<>();

    public List<String> getAllowedOrigins() {
        return allowedOrigins;
    }

    public void setAllowedOrigins(List<String> allowedOrigins) {
        this.allowedOrigins = allowedOrigins == null ? new ArrayList<>() : allowedOrigins;
    }
}
