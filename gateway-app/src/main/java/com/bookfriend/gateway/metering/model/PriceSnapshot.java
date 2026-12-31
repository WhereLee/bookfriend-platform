package com.bookfriend.gateway.metering.model;

/** Immutable price snapshot captured when a request is admitted (architecture INV-06). */
public record PriceSnapshot(long priceRuleId, long inputUnitPrice, long outputUnitPrice) {}
