package com.bookfriend.gateway.wallet.model;

/** The two credit buckets of a reader wallet. */
public enum Bucket {
    SUBSCRIPTION("USER_SUBSCRIPTION"),
    PACK("USER_PACK");

    private final String accountType;

    Bucket(String accountType) {
        this.accountType = accountType;
    }

    public String accountType() {
        return accountType;
    }
}
