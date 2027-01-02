package com.bookfriend.gateway.port;

import java.util.List;

/** Read-only catalog/subscription lookup for payment order pricing (billing implements). */
public interface BillingCatalogQuery {

    String TYPE_PLAN = "PLAN";
    String TYPE_PACK = "PACK";

    List<Product> listActiveProducts();

    /** Active plan for the code, or {@code null} when missing or not ACTIVE. */
    Product findActivePlan(String code);

    /** Active credit pack for the code, or {@code null} when missing or not ACTIVE. */
    Product findActivePack(String code);

    boolean hasActiveSubscription(long userId);

    record Product(
            String productType, String code, String name, long priceCents, long includedMicros, Integer periodDays) {}
}
