package com.bookfriend.gateway.gateway.admission;

/** Handle returned by {@link AdmissionGate#acquire}; released exactly once with actual token usage. */
public record AdmissionLease(long userId, String inflightKey, String tpmKey, long reservedTokens) {}
