package com.bookfriend.gateway.config;

/** Local dev seed settings ({@code bf.gateway.dev-seed.*}). */
public class DevSeed {

    private String mockUpstreamBaseUrl = "http://127.0.0.1:18090/v1";

    public String getMockUpstreamBaseUrl() {
        return mockUpstreamBaseUrl;
    }

    public void setMockUpstreamBaseUrl(String mockUpstreamBaseUrl) {
        this.mockUpstreamBaseUrl = mockUpstreamBaseUrl;
    }
}
