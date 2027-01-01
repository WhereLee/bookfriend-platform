package com.bookfriend.gateway.port;

/** Read-only four-bucket wallet snapshot (wallet implements). */
public interface WalletEvidenceQuery {

    WalletSnapshot find(long userId);

    record WalletSnapshot(long subBalanceMicros, long subHeldMicros, long packBalanceMicros, long packHeldMicros) {}
}
