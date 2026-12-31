package com.bookfriend.gateway.wallet.model;

import com.bookfriend.gateway.common.money.Micros;

/** How a hold was split across the two credit buckets (subscription bucket first, then pack). */
public record HoldOutcome(Micros subHoldMicros, Micros packHoldMicros) {}
