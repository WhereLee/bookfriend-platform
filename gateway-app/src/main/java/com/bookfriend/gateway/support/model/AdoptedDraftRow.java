package com.bookfriend.gateway.support.model;

/** One ops reply that adopted an assistant draft (message body + stored draft output). */
public class AdoptedDraftRow {

    private String body;
    private String outputJson;

    public String getBody() {
        return body;
    }

    public void setBody(String body) {
        this.body = body;
    }

    public String getOutputJson() {
        return outputJson;
    }

    public void setOutputJson(String outputJson) {
        this.outputJson = outputJson;
    }
}
